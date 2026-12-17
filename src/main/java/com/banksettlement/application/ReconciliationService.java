package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
import java.util.stream.Collectors;
/**
 * 대사(reconciliation): 정산 결과(entry)와 원거래 합계가 서로 맞는지를 독립적으로 다시 계산해 검증한다.
 * 1) 성공 entry 순액 합계 == 이 배치로 정산된 거래의 부호 합계
 * 2) 계좌별 entry 순액 == 그 계좌 거래 합계
 * 3) entry의 잔액 변화량(after-before) == 순액
 */
@Service
public class ReconciliationService {
    private final SettlementBatchRepository batches; private final TransactionRepository transactions;
    private final SettlementEntryRepository entries;
    public ReconciliationService(SettlementBatchRepository batches, TransactionRepository transactions,
                                 SettlementEntryRepository entries) {
        this.batches = batches; this.transactions = transactions; this.entries = entries;
    }
    public record Mismatch(Long accountId, String accountNumber, String reason, long entryNetAmount, long transactionNetAmount) {}
    public record Report(Long batchId, String settlementKey, boolean balanced,
                         long entryTotalNetAmount, long transactionTotalNetAmount,
                         int settledTransactionCount, List<Mismatch> mismatches) {}

    @Transactional(readOnly = true)
    public Report reconcile(Long batchId) {
        SettlementBatch batch = batches.findById(batchId)
                .orElseThrow(() -> new NotFoundException("정산 배치를 찾을 수 없습니다: " + batchId));
        List<Transaction> settled = transactions.findBySettlementBatchId(batchId);
        Map<Long, Long> txNetByAccount = settled.stream().collect(Collectors.groupingBy(
                t -> t.getAccount().getId(), Collectors.summingLong(Transaction::signedAmount)));
        List<SettlementEntry> success = entries.findByBatchIdOrderByAccountIdAsc(batchId).stream()
                .filter(e -> e.getStatus() == EntryStatus.SUCCESS).toList();

        List<Mismatch> mismatches = new ArrayList<>();
        for (SettlementEntry entry : success) {
            Long accountId = entry.getAccount().getId();
            long txNet = txNetByAccount.getOrDefault(accountId, 0L);
            if (entry.getNetAmount() != txNet)
                mismatches.add(new Mismatch(accountId, entry.getAccount().getAccountNumber(),
                        "entry 순액과 거래 합계가 다릅니다.", entry.getNetAmount(), txNet));
            else if (!entry.balanceDeltaMatches())
                mismatches.add(new Mismatch(accountId, entry.getAccount().getAccountNumber(),
                        "잔액 변화량이 순액과 다릅니다.", entry.getNetAmount(), txNet));
        }
        long entryTotal = success.stream().mapToLong(SettlementEntry::getNetAmount).reduce(0L, Math::addExact);
        long txTotal = settled.stream().mapToLong(Transaction::signedAmount).reduce(0L, Math::addExact);
        boolean balanced = mismatches.isEmpty() && entryTotal == txTotal;
        return new Report(batchId, batch.getSettlementKey(), balanced, entryTotal, txTotal, settled.size(), mismatches);
    }
}
