package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
/**
 * 배치 상태 전이를 짧은 트랜잭션으로 분리한다.
 * 행 잠금(select ... for update)으로 두 실행 요청 중 하나만 RUNNING으로 전이시킨다.
 */
@Component
public class BatchClaimer {
    private final SettlementBatchRepository batches; private final SettlementEntryRepository entries;
    private final AuditLogRepository auditLogs;
    public BatchClaimer(SettlementBatchRepository batches, SettlementEntryRepository entries, AuditLogRepository auditLogs) {
        this.batches = batches; this.entries = entries; this.auditLogs = auditLogs;
    }
    public record Claim(SettlementBatch batch, boolean alreadyCompleted) {}

    @Transactional
    public Claim claim(Long batchId, String actor) {
        SettlementBatch batch = batches.findByIdForUpdate(batchId)
                .orElseThrow(() -> new NotFoundException("정산 배치를 찾을 수 없습니다: " + batchId));
        if (batch.isCompleted()) return new Claim(batch, true);
        if (batch.getStatus() == SettlementStatus.RUNNING)
            throw new SettlementAlreadyRunningException(batch.getSettlementKey());
        batch.start(); // REVERSED면 여기서 거부된다
        auditLogs.save(new AuditLog(actor, "SETTLEMENT_STARTED", "SETTLEMENT", batch.getSettlementKey(), "실행 시작"));
        return new Claim(batch, false);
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
