package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
/**
 * 대사(reconciliation): 정산 결과(entry)와 원거래 합계가 서로 맞는지를 독립적으로 다시 계산해 검증한다.
 * 거래 전건을 올리지 않고 계좌별 집계 쿼리로 비교한다.
 * 1) entry 순액 합계 == 이 배치로 정산된 거래의 부호 합계
 * 2) 계좌별 entry 순액 == 그 계좌 거래 합계 (부분 실패 entry도 반영된 누적값 기준이라 함께 검증한다)
 * 3) entry의 단위별 실제 잔액 변화량 누적(appliedDelta) == 순액
 *    잔액 구간(balanceAfter-balanceBefore)은 처리 단위 사이에 실시간 이체가 끼면
 *    순액과 달라지는 게 정상이라 대사 기준으로 쓰지 않는다(거짓 불일치 방지).
 * 4) 역분개된 배치는 역분개 순액 합계 == -entry 순액 합계 (원본 + 역분개 = 0)
 * 5) 같은 영업일에 실시간으로 이미 반영된 거래(REALTIME 채널)의 순액 합계 == 0
 *    실시간 이체는 출금/입금 쌍이라 전체 순액이 0이어야 하고, 배치가 이 거래들을
 *    다시 반영했다면 entry 합계(1)와 어긋나 여기서도 드러난다.
 * 6) 미정산 잔량(같은 영업일 PENDING 건수)을 pendingTransactionCount로 항상 노출한다.
 *    완료(COMPLETED)·역분개(REVERSED) 배치는 "그 영업일이 다 정산됐다"는 주장이므로
 *    잔량이 있으면 balanced=false다(완료 후 늦게 들어온 거래가 거짓 balanced에 숨지 않는다).
 *    READY/RUNNING/PARTIALLY_FAILED는 잔량이 있는 게 정상 상태라 balanced는
 *    정산된 부분의 정합성(1~5)만 뜻하고, 잔량은 건수로 따로 드러난다.
 *    늦은 거래는 완료된 배치를 재실행하면 추가 정산된다(BatchClaimer).
 *
 * 역분개 후에도 원본 entry/거래는 그대로이므로 1)~3)은 역분개 전과 똑같이 성립해야 하고,
 * 4)가 "되돌린 금액이 원래 금액과 정확히 반대인가"를 추가로 검증한다.
 */
@Service
public class ReconciliationService {
    private static final List<TransactionType> POSITIVE_TYPES =
            List.of(TransactionType.DEPOSIT, TransactionType.TRANSFER_IN);
    private final SettlementBatchRepository batches; private final TransactionRepository transactions;
    private final SettlementEntryRepository entries;
    public ReconciliationService(SettlementBatchRepository batches, TransactionRepository transactions,
                                 SettlementEntryRepository entries) {
        this.batches = batches; this.transactions = transactions; this.entries = entries;
    }
    public record Mismatch(Long accountId, String accountNumber, String reason, long entryNetAmount, long transactionNetAmount) {}
    public record Report(Long batchId, String settlementKey, boolean balanced,
                         long entryTotalNetAmount, long transactionTotalNetAmount,
                         int settledTransactionCount, List<Mismatch> mismatches,
                         boolean reversed, long reversalTotalNetAmount,
                         int realtimeTransactionCount, long realtimeNetAmount,
                         long pendingTransactionCount) {}

    @Transactional(readOnly = true)
    public Report reconcile(Long batchId) {
        SettlementBatch batch = batches.findById(batchId)
                .orElseThrow(() -> new NotFoundException("정산 배치를 찾을 수 없습니다: " + batchId));
        Map<Long, TransactionRepository.AccountNetView> txByAccount = new HashMap<>();
        for (TransactionRepository.AccountNetView view
                : transactions.sumSettledByAccount(batchId, POSITIVE_TYPES))
            txByAccount.put(view.getAccountId(), view);
        List<SettlementEntryRepository.EntryNetView> entryViews = entries.findNetByBatchId(batchId);

        List<Mismatch> mismatches = new ArrayList<>();
        Set<Long> entryAccountIds = new HashSet<>();
        long entryTotal = 0;
        for (SettlementEntryRepository.EntryNetView entry : entryViews) {
            entryAccountIds.add(entry.getAccountId());
            entryTotal = Math.addExact(entryTotal, entry.getNetAmount());
            TransactionRepository.AccountNetView tx = txByAccount.get(entry.getAccountId());
            long txNet = tx == null ? 0L : tx.getNetAmount();
            if (entry.getNetAmount() != txNet)
                mismatches.add(new Mismatch(entry.getAccountId(), entry.getAccountNumber(),
                        "entry 순액과 거래 합계가 다릅니다.", entry.getNetAmount(), txNet));
            else if (entry.getAppliedDelta() != entry.getNetAmount())
                mismatches.add(new Mismatch(entry.getAccountId(), entry.getAccountNumber(),
                        "실제 잔액 변화량 누적값이 순액과 다릅니다.", entry.getNetAmount(), txNet));
        }
        // 정산된 거래는 있는데 entry가 없는 계좌도 불일치다
        long txTotal = 0;
        long settledCount = 0;
        for (TransactionRepository.AccountNetView tx : txByAccount.values()) {
            txTotal = Math.addExact(txTotal, tx.getNetAmount());
            settledCount += tx.getTransactionCount();
            if (!entryAccountIds.contains(tx.getAccountId()))
                mismatches.add(new Mismatch(tx.getAccountId(), tx.getAccountNumber(),
                        "정산된 거래는 있는데 entry가 없습니다.", 0, tx.getNetAmount()));
        }
        long reversalTotal = entries.sumReversalNetAmountByBatchId(batchId);
        // 실시간 반영분은 배치 entry에 들어가지 않는다. 쌍(출금/입금)의 순액이 0인지로 검증한다.
        TransactionRepository.RealtimeTotalsView realtime = transactions.sumRealtimeTotals(
                batch.getBusinessDate(), TransactionChannel.REALTIME, POSITIVE_TYPES);
        long pendingCount = transactions.countByBusinessDateAndStatus(
                batch.getBusinessDate(), TransactionStatus.PENDING);
        boolean claimsComplete = batch.isCompleted() || batch.isReversed();
        boolean balanced = mismatches.isEmpty() && entryTotal == txTotal
                && (!batch.isReversed() || reversalTotal == -entryTotal)
                && realtime.getNetAmount() == 0
                && (!claimsComplete || pendingCount == 0);
        return new Report(batchId, batch.getSettlementKey(), balanced, entryTotal, txTotal,
                Math.toIntExact(settledCount), mismatches, batch.isReversed(), reversalTotal,
                Math.toIntExact(realtime.getTransactionCount()), realtime.getNetAmount(),
                pendingCount);
    }
}
