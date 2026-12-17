package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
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
        batch.start();
        auditLogs.save(new AuditLog(actor, "SETTLEMENT_STARTED", "SETTLEMENT", batch.getSettlementKey(), "실행 시작"));
        return new Claim(batch, false);
    }

    @Transactional
    public SettlementBatch finish(Long batchId, int failedAccounts, String actor) {
        SettlementBatch batch = batches.findByIdForUpdate(batchId).orElseThrow();
        List<SettlementEntry> success = entries.findByBatchIdOrderByAccountIdAsc(batchId).stream()
                .filter(e -> e.getStatus() == EntryStatus.SUCCESS).toList();
        long totalNet = success.stream().mapToLong(SettlementEntry::getNetAmount).reduce(0L, Math::addExact);
        int settledCount = success.stream().mapToInt(SettlementEntry::getTransactionCount).sum();
        batch.finish(totalNet, settledCount, failedAccounts);
        auditLogs.save(new AuditLog(actor, "SETTLEMENT_FINISHED", "SETTLEMENT", batch.getSettlementKey(),
                "상태 " + batch.getStatus() + ", 순액 합계 " + totalNet + "원, 정산 " + settledCount + "건, 실패 계좌 " + failedAccounts));
        return batch;
    }
}
