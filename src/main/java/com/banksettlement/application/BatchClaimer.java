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
 * RUNNING 복구: 실행 주체는 처리 도중 하트비트를 갱신한다.
 * RUNNING인데 하트비트가 타임아웃보다 오래 끊겼으면 실행 주체가 죽은 것으로 보고,
 * 새 실행이 이어받아 재개한다. 이미 반영된 거래는 SETTLED라 다시 처리되지 않으므로
 * 중복 반영이 없고, 복구 사실은 감사 로그에 남는다.
 * 하트비트가 아직 살아 있는 RUNNING은 기존처럼 409로 막는다.
 */
@Component
public class BatchClaimer {
    private final SettlementBatchRepository batches; private final SettlementEntryRepository entries;
    private final AuditLogRepository auditLogs;
    private final Clock clock; private final SettlementProperties properties;
    public BatchClaimer(SettlementBatchRepository batches, SettlementEntryRepository entries,
                        AuditLogRepository auditLogs, Clock clock, SettlementProperties properties) {
        this.batches = batches; this.entries = entries; this.auditLogs = auditLogs;
        this.clock = clock; this.properties = properties;
    }
    public record Claim(SettlementBatch batch, boolean alreadyCompleted, boolean recovered) {}

    @Transactional
    public Claim claim(Long batchId, String actor) {
        SettlementBatch batch = batches.findByIdForUpdate(batchId)
                .orElseThrow(() -> new NotFoundException("정산 배치를 찾을 수 없습니다: " + batchId));
        if (batch.isCompleted()) return new Claim(batch, true, false);
        Instant now = clock.instant();
        if (batch.getStatus() == SettlementStatus.RUNNING) {
            Duration timeout = properties.recovery().heartbeatTimeout();
            if (!batch.isHeartbeatStale(now, timeout))
                throw new SettlementAlreadyRunningException(batch.getSettlementKey());
            Instant previousHeartbeat = batch.getHeartbeatAt();
            batch.resumeStale(now);
            auditLogs.save(new AuditLog(actor, "SETTLEMENT_RECOVERED", "SETTLEMENT", batch.getSettlementKey(),
                    "하트비트 중단으로 죽은 실행을 이어받아 재개 (마지막 하트비트 " + previousHeartbeat
                            + ", 타임아웃 " + timeout + ", 복구 " + batch.getRecoveryCount() + "회째)"));
            return new Claim(batch, false, true);
        }
        batch.start(now); // REVERSED면 여기서 거부된다
        auditLogs.save(new AuditLog(actor, "SETTLEMENT_STARTED", "SETTLEMENT", batch.getSettlementKey(), "실행 시작"));
        return new Claim(batch, false, false);
    }

    /** 실행 중 하트비트 갱신. 짧은 트랜잭션으로 분리해 본 처리와 섞이지 않는다. */
    @Transactional
    public void heartbeat(Long batchId) {
        batches.findById(batchId).ifPresent(batch -> batch.touchHeartbeat(clock.instant()));
    }

    /**
     * 실행 종료 확정. entry 순액은 "실제 반영된 누적값"이므로 성공/실패 entry를 가리지 않고 합산한다.
     * entry 최종 상태는 이번 실행에서 실패한 계좌 집합으로 확정한다.
     */
    @Transactional
    public SettlementBatch finish(Long batchId, Set<Long> failedAccountIds, String actor) {
        SettlementBatch batch = batches.findByIdForUpdate(batchId).orElseThrow();
        List<SettlementEntry> all = entries.findByBatchIdOrderByAccountIdAsc(batchId);
        for (SettlementEntry entry : all)
            entry.markFinalStatus(!failedAccountIds.contains(entry.getAccount().getId()));
        long totalNet = all.stream().mapToLong(SettlementEntry::getNetAmount).reduce(0L, Math::addExact);
        int settledCount = all.stream().mapToInt(SettlementEntry::getTransactionCount).sum();
        batch.finish(totalNet, settledCount, failedAccountIds.size());
        auditLogs.save(new AuditLog(actor, "SETTLEMENT_FINISHED", "SETTLEMENT", batch.getSettlementKey(),
                "상태 " + batch.getStatus() + ", 순액 합계 " + totalNet + "원, 정산 " + settledCount
                        + "건, 실패 계좌 " + failedAccountIds.size()));
        return batch;
    }
}
