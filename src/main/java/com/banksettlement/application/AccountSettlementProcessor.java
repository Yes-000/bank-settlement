package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
import java.util.stream.Collectors;
/**
 * 처리 단위 하나를 하나의 DB 트랜잭션으로 정산한다.
 *
 * 처리 단위는 두 종류다.
 * - 단독 거래 단위: 한 계좌의 transferId 없는 거래 묶음
 * - 이체 단위: 같은 transferId를 가진 TRANSFER_OUT/TRANSFER_IN 쌍 (두 계좌)
 *
 * 이체 단위는 두 계좌를 한 트랜잭션에서 함께 반영하므로,
 * 보내는 쪽 잔액이 부족하면 받는 쪽도 반영되지 않는다(이체 원자성).
 * 단위끼리는 트랜잭션이 분리돼 있어 한 단위 실패가 다른 단위를 롤백하지 않는다(부분 실패 격리).
 * 계좌 잠금은 항상 계좌 id 오름차순으로 잡아 교착(deadlock)을 피한다.
 *
 * 단독 거래는 처리량 측정을 해보니 계좌마다 DB 트랜잭션을 여닫는 비용이 병목이라,
 * 여러 계좌를 한 청크로 묶어 커밋한다(processStandaloneChunk).
 * 청크 안에서도 계좌별로 먼저 시뮬레이션하므로 잔액 부족 계좌만 보류되고 나머지는 반영된다.
 * 즉 부분 실패 격리는 유지되고, 달라지는 것은 DB 오류 시 롤백 범위가 청크 단위가 된다는 점뿐이다.
 */
@Component
public class AccountSettlementProcessor {
    private final AccountRepository accounts; private final TransactionRepository transactions;
    private final SettlementEntryRepository entries; private final SettlementBatchRepository batches;
    public AccountSettlementProcessor(AccountRepository accounts, TransactionRepository transactions,
                                      SettlementEntryRepository entries, SettlementBatchRepository batches) {
        this.accounts = accounts; this.transactions = transactions; this.entries = entries; this.batches = batches;
    }
    /** failedAccountIds: 이번 단위에서 정산되지 못한 계좌들(성공이면 빈 목록) */
    public record Result(boolean success, List<Long> failedAccountIds, String failureReason) {
        static Result ok() { return new Result(true, List.of(), null); }
        static Result failed(List<Long> accountIds, String reason) { return new Result(false, accountIds, reason); }
    }

    @Transactional
    public Result process(Long batchId, List<Long> transactionIds) {
        SettlementBatch batch = batches.findById(batchId).orElseThrow();
        List<Transaction> pending = transactions.findAllById(transactionIds).stream()
                .filter(t -> t.getStatus() == TransactionStatus.PENDING).toList();
        if (pending.isEmpty()) return Result.ok(); // 이미 정산됨: 재실행해도 변화 없음

        // 계좌 id 오름차순으로 잠근다. 모든 단위가 같은 순서를 쓰므로 교착이 생기지 않는다.
        List<Long> accountIds = pending.stream().map(t -> t.getAccount().getId()).distinct().sorted().toList();
        Map<Long, Account> locked = new LinkedHashMap<>();
        for (Long accountId : accountIds) locked.put(accountId, accounts.findByIdForUpdate(accountId).orElseThrow());

        String invalidReason = validateTransferPair(pending);
        if (invalidReason != null) {
            // 쌍이 완성되지 않은 이체는 한쪽만 정산하지 않고 통째로 보류한다.
            for (Long accountId : accountIds)
                recordFailure(batch, locked.get(accountId), invalidReason);
            return Result.failed(accountIds, invalidReason);
        }

        Map<Long, List<Transaction>> byAccount = pending.stream()
                .collect(Collectors.groupingBy(t -> t.getAccount().getId()));
        Map<Long, Long> netByAccount = new HashMap<>();
        byAccount.forEach((accountId, txs) -> netByAccount.put(accountId,
                txs.stream().mapToLong(Transaction::signedAmount).reduce(0L, Math::addExact)));

        // 반영 전에 전 계좌를 시뮬레이션한다. 하나라도 잔액 부족이면 단위 전체를 보류한다.
        List<Long> insufficient = accountIds.stream()
                .filter(id -> locked.get(id).getBalance() + netByAccount.get(id) < 0).toList();
        if (!insufficient.isEmpty()) {
            String reason = null;
            for (Long accountId : accountIds) {
                Account account = locked.get(accountId);
                String accountReason;
                if (insufficient.contains(accountId)) {
                    accountReason = new InsufficientBalanceException(
                            account.getAccountNumber(), account.getBalance(), netByAccount.get(accountId)).getMessage();
                    reason = accountReason;
                } else {
                    accountReason = "이체 상대 계좌 잔액 부족으로 함께 보류됨";
                }
                recordFailure(batch, account, accountReason);
            }
            return Result.failed(accountIds, reason);
        }

        for (Long accountId : accountIds)
            applySuccess(batch, locked.get(accountId), byAccount.get(accountId), netByAccount.get(accountId));
        return Result.ok();
    }


    /**
     * 단독 거래 청크 처리: 여러 계좌를 한 DB 트랜잭션으로 정산한다.
     * 계좌별로 잔액을 시뮬레이션해 부족한 계좌만 보류하므로 부분 실패 격리는 계좌 단위와 같다.
     */
    @Transactional
    public Result processStandaloneChunk(Long batchId, Map<Long, List<Long>> transactionIdsByAccount) {
        SettlementBatch batch = batches.findById(batchId).orElseThrow();
        List<Long> allIds = transactionIdsByAccount.values().stream().flatMap(List::stream).toList();
        List<Transaction> pending = transactions.findAllById(allIds).stream()
                .filter(t -> t.getStatus() == TransactionStatus.PENDING && !t.isTransferLeg()).toList();
        if (pending.isEmpty()) return Result.ok();

        Map<Long, List<Transaction>> byAccount = pending.stream()
                .collect(Collectors.groupingBy(t -> t.getAccount().getId()));
        List<Long> accountIds = byAccount.keySet().stream().sorted().toList();
        // 계좌 잠금과 기존 entry 조회를 청크 단위 일괄 쿼리로 한다(계좌마다 쿼리하면 그게 병목이었다)
        Map<Long, Account> locked = accounts.findAllByIdForUpdate(accountIds).stream()
                .collect(Collectors.toMap(Account::getId, a -> a));
        Map<Long, SettlementEntry> entryByAccount = entries.findByBatchIdAndAccountIdIn(batchId, accountIds).stream()
                .collect(Collectors.toMap(e -> e.getAccount().getId(), e -> e));
        List<Long> failed = new ArrayList<>();
        List<Long> settledTxIds = new ArrayList<>();
        for (Long accountId : accountIds) {
            Account account = locked.get(accountId);
            SettlementEntry entry = entryByAccount.computeIfAbsent(accountId,
                    id -> new SettlementEntry(batch, account));
            List<Transaction> txs = byAccount.get(accountId);
            long net = txs.stream().mapToLong(Transaction::signedAmount).reduce(0L, Math::addExact);
            if (account.getBalance() + net < 0) {
                entry.recordFailure(account.getBalance(), new InsufficientBalanceException(
                        account.getAccountNumber(), account.getBalance(), net).getMessage());
                entries.save(entry);
                failed.add(accountId);
            } else {
                long before = account.getBalance();
                account.applyNet(net);
                txs.forEach(t -> settledTxIds.add(t.getId()));
                entry.recordSuccess(net, txs.size(), before, account.getBalance());
                entries.save(entry);
            }
        }
        if (!settledTxIds.isEmpty()) {
            int updated = transactions.markSettledBulk(settledTxIds, batch,
                    TransactionStatus.SETTLED, TransactionStatus.PENDING);
            if (updated != settledTxIds.size())
                throw new IllegalStateException("정산 중 거래 상태가 바뀌어 청크를 롤백합니다: 기대 "
                        + settledTxIds.size() + "건, 실제 " + updated + "건");
        }
        return failed.isEmpty() ? Result.ok() : Result.failed(failed, "잔액 부족 계좌 " + failed.size() + "개 보류");
    }

    private void applySuccess(SettlementBatch batch, Account account, List<Transaction> txs, long net) {
        long before = account.getBalance();
        account.applyNet(net);
        txs.forEach(t -> t.markSettled(batch));
        SettlementEntry entry = entryOf(batch, account);
        entry.recordSuccess(net, txs.size(), before, account.getBalance());
        entries.save(entry);
    }

    private void recordFailure(SettlementBatch batch, Account account, String reason) {
        SettlementEntry entry = entryOf(batch, account);
        entry.recordFailure(account.getBalance(), reason);
        entries.save(entry);
    }

    /**
     * 이체 단위 검증. transferId가 있는 거래가 섞여 있으면
     * 정확히 OUT 1건 + IN 1건, 금액 동일, 서로 다른 계좌여야 한다.
     * 단독 거래 단위(transferId 전부 없음)는 검증 대상이 아니다.
     */
    private String validateTransferPair(List<Transaction> pending) {
        boolean anyTransfer = pending.stream().anyMatch(Transaction::isTransferLeg);
        if (!anyTransfer) return null;
        String transferId = pending.get(0).getTransferId();
        boolean sameTransfer = pending.stream().allMatch(t -> transferId != null && transferId.equals(t.getTransferId()));
        if (!sameTransfer || pending.size() != 2)
            return "이체 상대 거래가 같은 영업일에 함께 수집되지 않아 보류됨 (transferId=" + transferId + ")";
        Transaction a = pending.get(0), b = pending.get(1);
        boolean pairTypes = (a.getType() == TransactionType.TRANSFER_OUT && b.getType() == TransactionType.TRANSFER_IN)
                || (a.getType() == TransactionType.TRANSFER_IN && b.getType() == TransactionType.TRANSFER_OUT);
        if (!pairTypes) return "이체 쌍의 유형이 올바르지 않아 보류됨 (transferId=" + transferId + ")";
        if (a.getAmount() != b.getAmount()) return "이체 쌍의 금액이 서로 달라 보류됨 (transferId=" + transferId + ")";
        if (a.getAccount().getId().equals(b.getAccount().getId()))
            return "같은 계좌 사이의 이체는 정산할 수 없어 보류됨 (transferId=" + transferId + ")";
        return null;
    }

    private SettlementEntry entryOf(SettlementBatch batch, Account account) {
        return entries.findByBatchIdAndAccountId(batch.getId(), account.getId())
                .orElseGet(() -> new SettlementEntry(batch, account)); // 저장은 상태 기록 뒤에 한다
    }
}
