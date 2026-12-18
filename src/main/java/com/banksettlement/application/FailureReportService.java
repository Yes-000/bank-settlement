package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 운영자용 실패 목록 조회.
 * 부분 실패한 배치에서 어떤 계좌가 왜 실패했고, 미정산 거래가 몇 건 남았고,
 * 몇 번 실패했는지와 실행/복구 이력을 한 번에 보여준다.
 */
@Service
public class FailureReportService {
    private final SettlementBatchRepository batches;
    private final SettlementEntryRepository entries;
    private final TransactionRepository transactions;
    private final AuditLogRepository auditLogs;

    public FailureReportService(SettlementBatchRepository batches, SettlementEntryRepository entries,
                                TransactionRepository transactions, AuditLogRepository auditLogs) {
        this.batches = batches; this.entries = entries;
        this.transactions = transactions; this.auditLogs = auditLogs;
    }

    public record FailureItem(Long accountId, String accountNumber, String failureReason,
                              int failureCount, Instant lastFailedAt, long pendingTransactionCount,
                              long settledNetAmount, int settledTransactionCount) {}

    public record ExecutionEvent(String actor, String action, String detail, Instant createdAt) {}

    public record Report(Long batchId, String settlementKey, SettlementStatus status,
                         int failedAccountCount, int recoveryCount,
                         List<FailureItem> failures, List<ExecutionEvent> executionHistory) {}

    @Transactional(readOnly = true)
    public Report failuresOf(Long batchId) { return failuresOf(batchId, 100); }

    /** 실패 목록/실행 이력은 limit(기본 100, 최대 500)까지만 돌려준다. 무제한 조회 방지. */
    @Transactional(readOnly = true)
    public Report failuresOf(Long batchId, int limit) {
        int cap = Math.min(Math.max(limit, 1), 500);
        SettlementBatch batch = batches.findById(batchId)
                .orElseThrow(() -> new NotFoundException("정산 배치를 찾을 수 없습니다: " + batchId));
        List<SettlementEntry> failed = entries.findByBatchIdAndStatus(batchId, EntryStatus.FAILED);
        Map<Long, Long> pendingByAccount = Map.of();
        if (!failed.isEmpty()) {
            List<Long> accountIds = failed.stream().map(e -> e.getAccount().getId()).distinct().toList();
            // IN 목록이 바인드 파라미터 한계를 넘지 않게 1000건 단위로 나눠 조회한다.
            Map<Long, Long> counts = new java.util.HashMap<>();
            for (int from = 0; from < accountIds.size(); from += 1000) {
                var chunk = accountIds.subList(from, Math.min(from + 1000, accountIds.size()));
                transactions.countPendingByAccount(batch.getBusinessDate(), TransactionStatus.PENDING, chunk)
                        .forEach(v -> counts.put(v.getAccountId(), v.getPendingCount()));
            }
            pendingByAccount = counts;
        }
        Map<Long, Long> pending = pendingByAccount;
        List<FailureItem> failures = failed.stream().limit(cap).map(entry -> new FailureItem(
                entry.getAccount().getId(), entry.getAccount().getAccountNumber(),
                entry.getFailureReason(), entry.getFailureCount(), entry.getLastFailedAt(),
                pending.getOrDefault(entry.getAccount().getId(), 0L),
                entry.getNetAmount(), entry.getTransactionCount())).toList();
        List<ExecutionEvent> history = auditLogs
                .findByTargetTypeAndTargetIdOrderByIdAsc("SETTLEMENT", batch.getSettlementKey()).stream()
                .map(a -> new ExecutionEvent(a.getActor(), a.getAction(), a.getDetail(), a.getCreatedAt()))
                .limit(cap).toList();
        return new Report(batch.getId(), batch.getSettlementKey(), batch.getStatus(),
                failed.size(), batch.getRecoveryCount(), failures, history);
    }
}
