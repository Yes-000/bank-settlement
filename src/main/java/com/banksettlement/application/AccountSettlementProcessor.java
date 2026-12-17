package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
/**
 * 계좌 한 개를 하나의 트랜잭션으로 정산한다.
 * 한 계좌가 실패해도 다른 계좌의 정산은 롤백되지 않는다(부분 실패 격리).
 */
@Component
public class AccountSettlementProcessor {
    private final AccountRepository accounts; private final TransactionRepository transactions;
    private final SettlementEntryRepository entries; private final SettlementBatchRepository batches;
    public AccountSettlementProcessor(AccountRepository accounts, TransactionRepository transactions,
                                      SettlementEntryRepository entries, SettlementBatchRepository batches) {
        this.accounts = accounts; this.transactions = transactions; this.entries = entries; this.batches = batches;
    }
    public record Result(boolean success, long netAmount, int transactionCount, String failureReason) {}

    @Transactional
    public Result process(Long batchId, Long accountId, List<Long> transactionIds) {
        SettlementBatch batch = batches.findById(batchId).orElseThrow();
        Account account = accounts.findByIdForUpdate(accountId).orElseThrow();
        List<Transaction> pending = transactions.findAllById(transactionIds).stream()
                .filter(t -> t.getStatus() == TransactionStatus.PENDING).toList();
        if (pending.isEmpty()) return new Result(true, 0, 0, null); // 이미 정산됨: 재실행해도 변화 없음
        long net = pending.stream().mapToLong(Transaction::signedAmount).reduce(0L, Math::addExact);
        SettlementEntry entry = entries.findByBatchIdAndAccountId(batchId, accountId)
                .orElseGet(() -> new SettlementEntry(batch, account));
        long before = account.getBalance();
        try {
            account.applyNet(net);
        } catch (InsufficientBalanceException e) {
            // 거래는 PENDING으로 남겨 재처리 대상이 되게 하고, 실패 사실만 기록한다.
            entry.recordFailure(net, pending.size(), before, e.getMessage());
            entries.save(entry);
            return new Result(false, net, pending.size(), e.getMessage());
        }
        pending.forEach(t -> t.markSettled(batch));
        entry.recordSuccess(net, pending.size(), before, account.getBalance());
        entries.save(entry);
        return new Result(true, net, pending.size(), null);
    }
}
