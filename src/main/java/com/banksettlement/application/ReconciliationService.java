package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
import java.util.stream.Collectors;
/**
 * 대사(reconciliation): 정산 결과(entry)와 원거래 합계가 서로 맞는지를 독립적으로 다시 계산해 검증한다.
 * 1) entry 순액 합계 == 이 배치로 정산된 거래의 부호 합계
 * 2) 계좌별 entry 순액 == 그 계좌 거래 합계 (부분 실패 entry도 반영된 누적값 기준이라 함께 검증한다)
 * 3) entry의 잔액 변화량(after-before) == 순액
 * 4) 역분개된 배치는 역분개 순액 합계 == -entry 순액 합계 (원본 + 역분개 = 0)
 * 5) 같은 영업일에 실시간으로 이미 반영된 거래(REALTIME 채널)의 순액 합계 == 0
 *    실시간 이체는 출금/입금 쌍이라 전체 순액이 0이어야 하고, 배치가 이 거래들을
 *    다시 반영했다면 entry 합계(1)와 어긋나 여기서도 드러난다.
 *
 * 역분개 후에도 원본 entry/거래는 그대로이므로 1)~3)은 역분개 전과 똑같이 성립해야 하고,
 * 4)가 "되돌린 금액이 원래 금액과 정확히 반대인가"를 추가로 검증한다.
 */
@Service
public class ReconciliationService {
    private final SettlementBatchRepository batches; private final TransactionRepository transactions;
    private final SettlementEntryRepository entries; private final ReversalEntryRepository reversals;
    public ReconciliationService(SettlementBatchRepository batches, TransactionRepository transactions,
                                 SettlementEntryRepository entries, ReversalEntryRepository reversals) {
        this.batches = batches; this.transactions = transactions;
        this.entries = entries; this.reversals = reversals;
    }
    public record Mismatch(Long accountId, String accountNumber, String reason, long entryNetAmount, long transactionNetAmount) {}
    public record Report(Long batchId, String settlementKey, boolean balanced,
                         long entryTotalNetAmount, long transactionTotalNetAmount,
                         int settledTransactionCount, List<Mismatch> mismatches,
                         boolean reversed, long reversalTotalNetAmount,
                         int realtimeTransactionCount, long realtimeNetAmount) {}

    @Transactional(readOnly = true)
    public Report reconcile(Long batchId) {
        SettlementBatch batch = batches.findById(batchId)
                .orElseThrow(() -> new NotFoundException("정산 배치를 찾을 수 없습니다: " + batchId));
        List<Transaction> settled = transactions.findBySettlementBatchId(batchId);
        Map<Long, Long> txNetByAccount = settled.stream().collect(Collectors.groupingBy(
                t -> t.getAccount().getId(), Collectors.summingLong(Transaction::signedAmount)));
        Map<Long, String> accountNumberById = settled.stream().collect(Collectors.toMap(
                t -> t.getAccount().getId(), t -> t.getAccount().getAccountNumber(), (a, b) -> a));
        List<SettlementEntry> allEntries = entries.findByBatchIdOrderByAccountIdAsc(batchId);

        List<Mismatch> mismatches = new ArrayList<>();
        Set<Long> entryAccountIds = new HashSet<>();
        for (SettlementEntry entry : allEntries) {
            Long accountId = entry.getAccount().getId();
            entryAccountIds.add(accountId);
            long txNet = txNetByAccount.getOrDefault(accountId, 0L);
            if (entry.getNetAmount() != txNet)
                mismatches.add(new Mismatch(accountId, entry.getAccount().getAccountNumber(),
                        "entry 순액과 거래 합계가 다릅니다.", entry.getNetAmount(), txNet));
            else if (!entry.balanceDeltaMatches())
                mismatches.add(new Mismatch(accountId, entry.getAccount().getAccountNumber(),
                        "잔액 변화량이 순액과 다릅니다.", entry.getNetAmount(), txNet));
        }
        // 정산된 거래는 있는데 entry가 없는 계좌도 불일치다
        for (Map.Entry<Long, Long> e : txNetByAccount.entrySet()) {
            if (!entryAccountIds.contains(e.getKey()))
                mismatches.add(new Mismatch(e.getKey(), accountNumberById.get(e.getKey()),
                        "정산된 거래는 있는데 entry가 없습니다.", 0, e.getValue()));
        }
        long entryTotal = allEntries.stream().mapToLong(SettlementEntry::getNetAmount).reduce(0L, Math::addExact);
        long txTotal = settled.stream().mapToLong(Transaction::signedAmount).reduce(0L, Math::addExact);
        long reversalTotal = reversals.findByBatchIdOrderByAccountIdAsc(batchId).stream()
                .mapToLong(ReversalEntry::getNetAmount).reduce(0L, Math::addExact);
        // 실시간 반영분은 배치 entry에 들어가지 않는다. 쌍(출금/입금)의 순액이 0인지로 검증한다.
        List<Transaction> realtime = transactions.findByBusinessDateAndChannel(
                batch.getBusinessDate(), TransactionChannel.REALTIME);
        long realtimeNet = realtime.stream().mapToLong(Transaction::signedAmount).reduce(0L, Math::addExact);
        boolean balanced = mismatches.isEmpty() && entryTotal == txTotal
                && (!batch.isReversed() || reversalTotal == -entryTotal)
                && realtimeNet == 0;
        return new Report(batchId, batch.getSettlementKey(), balanced, entryTotal, txTotal,
                settled.size(), mismatches, batch.isReversed(), reversalTotal,
                realtime.size(), realtimeNet);
    }
}
