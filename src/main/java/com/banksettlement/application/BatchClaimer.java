package com.banksettlement.application;
import com.banksettlement.config.SettlementProperties;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;
/**
 * 배치 상태 전이를 짧은 트랜잭션으로 분리한다.
 * 행 잠금(select ... for update)으로 두 실행 요청 중 하나만 RUNNING으로 전이시킨다.
 *
 * 실행 소유권(fencing): claim할 때마다 실행 토큰을 발급한다. heartbeat와 finish는
 * RUNNING이면서 토큰이 일치할 때만 허용되므로, stale 판정된 옛 실행이 뒤늦게
 * finish를 호출해도 그 사이 완료·역분개된 배치를 되살릴 수 없고, 옛 실행의
 * heartbeat가 새 실행의 사망을 가리지도 못한다.
 *
 * RUNNING 복구: 실행 주체는 처리 도중 하트비트를 갱신한다.
 * RUNNING인데 하트비트가 타임아웃보다 오래 끊겼으면 실행 주체가 죽은 것으로 보고,
 * 새 실행이 이어받아 재개한다. 이미 반영된 거래는 SETTLED라 다시 처리되지 않으므로
 * 중복 반영이 없고, 복구 사실은 감사 로그에 남는다.
 * 하트비트가 아직 살아 있는 RUNNING은 기존처럼 409로 막는다.
 *
 * 늦은 거래: 완료된 배치를 재실행하면, 같은 영업일에 미정산 거래가 없을 때만
 * 기존 결과를 그대로 돌려준다(실행 멱등성). 미정산 거래가 있으면 배치를 다시 열어
 * 추가 정산한다. 완료 후 들어온 거래가 영구 미정산으로 남지 않게 하는 경로다.
 */
@Component
public class BatchClaimer {
    private final SettlementBatchRepository batches; private final SettlementEntryRepository entries;
    private final TransactionRepository transactions;
    private final AuditLogRepository auditLogs;
    private final Clock clock; private final SettlementProperties properties;
    public BatchClaimer(SettlementBatchRepository batches, SettlementEntryRepository entries,
                        TransactionRepository transactions,
                        AuditLogRepository auditLogs, Clock clock, SettlementProperties properties) {
        this.batches = batches; this.entries = entries; this.transactions = transactions;
        this.auditLogs = auditLogs; this.clock = clock; this.properties = properties;
    }
    /** executionToken: 이번 실행의 소유권 토큰. 이미 완료된 배치면 null이다. */
    public record Claim(SettlementBatch batch, boolean alreadyCompleted, boolean recovered,
                        String executionToken) {}

    @Transactional
    public Claim claim(Long batchId, String actor) {
        SettlementBatch batch = batches.findByIdForUpdate(batchId)
                .orElseThrow(() -> new NotFoundException("정산 배치를 찾을 수 없습니다: " + batchId));
        Instant now = clock.instant();
        String token = UUID.randomUUID().toString();
        if (batch.isCompleted()) {
            long pending = transactions.countByBusinessDateAndStatus(
                    batch.getBusinessDate(), TransactionStatus.PENDING);
            if (pending == 0) return new Claim(batch, true, false, null);
            batch.reopenForLateTransactions(now, token);
            auditLogs.save(new AuditLog(actor, "SETTLEMENT_REOPENED", "SETTLEMENT", batch.getSettlementKey(),
                    "완료 후 같은 영업일로 들어온 미정산 거래 " + pending + "건을 추가 정산하기 위해 다시 엶",
                    now));
            return new Claim(batch, false, false, token);
        }
        if (batch.getStatus() == SettlementStatus.RUNNING) {
            Duration timeout = properties.recovery().heartbeatTimeout();
            if (!batch.isHeartbeatStale(now, timeout))
                throw new SettlementAlreadyRunningException(batch.getSettlementKey());
            Instant previousHeartbeat = batch.getHeartbeatAt();
            batch.resumeStale(now, token);
            auditLogs.save(new AuditLog(actor, "SETTLEMENT_RECOVERED", "SETTLEMENT", batch.getSettlementKey(),
                    "하트비트 중단으로 죽은 실행을 이어받아 재개 (마지막 하트비트 " + previousHeartbeat
                            + ", 타임아웃 " + timeout + ", 복구 " + batch.getRecoveryCount() + "회째)",
                    now));
            return new Claim(batch, false, true, token);
        }
        batch.start(now, token); // REVERSED면 여기서 거부된다
        auditLogs.save(new AuditLog(actor, "SETTLEMENT_STARTED", "SETTLEMENT", batch.getSettlementKey(),
                "실행 시작", now));
        return new Claim(batch, false, false, token);
    }

    /**
     * 실행 중 하트비트 갱신. 짧은 트랜잭션으로 분리해 본 처리와 섞이지 않는다.
     * 소유권을 잃은 실행의 갱신은 조건부 UPDATE에서 0건으로 무시된다.
     */
    @Transactional
    public void heartbeat(Long batchId, String executionToken) {
        batches.touchHeartbeatIfOwner(batchId, executionToken, clock.instant(), SettlementStatus.RUNNING);
    }

    /**
     * 실행 종료 확정. 소유권 토큰이 일치하는 RUNNING 실행만 종료할 수 있다.
     * stale 실행의 finish는 여기서 거부돼 완료·역분개된 배치를 덮어쓰지 못한다.
     * entry 순액은 "실제 반영된 누적값"이므로 성공/실패 entry를 가리지 않고 합산한다.
     * entry 최종 상태는 이번 실행에서 실패한 계좌 집합으로 확정한다.
     */
    @Transactional
    public SettlementBatch finish(Long batchId, String executionToken,
                                  Set<Long> failedAccountIds, String actor) {
        SettlementBatch batch = batches.findByIdForUpdate(batchId).orElseThrow();
        if (!batch.isExecutionOwner(executionToken))
            throw new IllegalStateException("실행 소유권을 잃어 정산을 종료할 수 없습니다: "
                    + batch.getSettlementKey() + " (현재 상태 " + batch.getStatus() + ")");
        List<SettlementEntry> all = entries.findByBatchIdOrderByAccountIdAsc(batchId);
        for (SettlementEntry entry : all)
            entry.markFinalStatus(!failedAccountIds.contains(entry.getAccount().getId()));
        long totalNet = all.stream().mapToLong(SettlementEntry::getNetAmount).reduce(0L, Math::addExact);
        int settledCount = all.stream().mapToInt(SettlementEntry::getTransactionCount).sum();
        Instant now = clock.instant();
        batch.finish(totalNet, settledCount, failedAccountIds.size(), now);
        auditLogs.save(new AuditLog(actor, "SETTLEMENT_FINISHED", "SETTLEMENT", batch.getSettlementKey(),
                "상태 " + batch.getStatus() + ", 순액 합계 " + totalNet + "원, 정산 " + settledCount
                        + "건, 실패 계좌 " + failedAccountIds.size(), now));
        return batch;
    }
}
