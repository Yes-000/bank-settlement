package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.time.Clock;
import java.util.*;
import java.util.stream.Collectors;
/**
 * 처리 단위 하나를 하나의 DB 트랜잭션으로 정산한다.
 *
 * 처리 단위는 세 종류다.
 * - 단독 거래 단위: 한 계좌의 입출금(DEPOSIT/WITHDRAWAL) 거래 묶음
 * - 이체 단위: 같은 transferId를 가진 TRANSFER_OUT/TRANSFER_IN 쌍 (두 계좌)
 * - 고아 이체 단위: transferId 없는 이체 거래 1건. 상대 쌍을 확인할 수 없어
 *   한쪽만 반영하지 않고 실패 사유를 entry에 남긴 채 보류한다.
 *
 * 이체 단위는 두 계좌를 한 트랜잭션에서 함께 반영하므로,
 * 보내는 쪽 잔액이 부족하면 받는 쪽도 반영되지 않는다(이체 원자성).
 * 단위끼리는 트랜잭션이 분리돼 있어 한 단위 실패가 다른 단위를 롤백하지 않는다(부분 실패 격리).
 * 계좌 잠금은 항상 계좌 id 오름차순으로 잡아 교착(deadlock)을 피한다.
 *
 * 동시 실행 이중 반영 방지(C1): 키만 다른 두 배치가 같은 영업일을 동시에 정산하면
 * 둘 다 같은 PENDING 거래를 수집할 수 있다. 그래서 계좌 잠금을 잡은 뒤 거래 상태를
 * DB에서 다시 읽어 이미 정산된 거래를 걸러내고, 잔액 반영 직전에는
 * PENDING 조건부 UPDATE의 갱신 건수까지 검사한다. 어느 한쪽이 먼저 반영했으면
 * 다른 쪽은 그 거래를 건너뛰거나(재조회) 롤백한다(건수 검사).
 *
 * 단독 거래는 처리량 측정을 해보니 계좌마다 DB 트랜잭션을 여닫는 비용이 병목이라,
 * 여러 계좌를 한 청크로 묶어 커밋한다(processStandaloneChunk).
 * 청크 안에서도 계좌별로 먼저 시뮬레이션하므로 잔액 부족 계좌만 보류되고 나머지는 반영된다.
 * 즉 부분 실패 격리는 유지되고, 달라지는 것은 DB 오류 시 롤백 범위가 청크 단위가 된다는 점뿐이다.
 *
 * IN 목록은 PostgreSQL 바인드 파라미터 한계(65,535)에 닿지 않게 1000건 단위로 나눠 조회/갱신한다.
 */
@Component
public class AccountSettlementProcessor {
    /** IN 목록 상한. 이 단위로 나눠 조회·잠금·상태 전이를 한다. */
    static final int IN_LIMIT = 1000;
    private final AccountRepository accounts; private final TransactionRepository transactions;
    private final SettlementEntryRepository entries; private final SettlementBatchRepository batches;
    private final Clock clock;
    public AccountSettlementProcessor(AccountRepository accounts, TransactionRepository transactions,
                                      SettlementEntryRepository entries, SettlementBatchRepository batches,
                                      Clock clock) {
        this.accounts = accounts; this.transactions = transactions; this.entries = entries;
        this.batches = batches; this.clock = clock;
    }
    /** failedAccountIds: 이번 단위에서 정산되지 못한 계좌들(성공이면 빈 목록) */
    public record Result(boolean success, List<Long> failedAccountIds, String failureReason) {
        static Result ok() { return new Result(true, List.of(), null); }
        static Result failed(List<Long> accountIds, String reason) { return new Result(false, accountIds, reason); }
    }

    @Transactional
    public Result process(Long batchId, List<Long> transactionIds) {
        SettlementBatch batch = batches.findById(batchId).orElseThrow();
        List<Transaction> candidates = loadByIds(transactionIds).stream()
                .filter(t -> t.getStatus() == TransactionStatus.PENDING).toList();
        if (candidates.isEmpty()) return Result.ok(); // 이미 정산됨: 재실행해도 변화 없음

        // 계좌 id 오름차순으로 잠근다. 모든 단위가 같은 순서를 쓰므로 교착이 생기지 않는다.
        List<Long> lockAccountIds = candidates.stream().map(t -> t.getAccount().getId())
                .distinct().sorted().toList();
        Map<Long, Account> locked = lockAccounts(lockAccountIds);

        // 잠금 전에 읽은 PENDING 상태를 믿지 않는다. 동시 배치가 먼저 반영했으면 여기서 걸러진다.
        Set<Long> stillPending = stillPendingIds(candidates.stream().map(Transaction::getId).toList());
        List<Transaction> pending = candidates.stream()
                .filter(t -> stillPending.contains(t.getId())).toList();
        if (pending.isEmpty()) return Result.ok();
        List<Long> accountIds = pending.stream().map(t -> t.getAccount().getId())
                .distinct().sorted().toList();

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
                .filter(id -> wouldGoNegative(locked.get(id).getBalance(), netByAccount.get(id))).toList();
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

        // 잔액을 건드리기 전에 조건부 전이로 이 단위의 거래를 선점한다.
        // 건수가 다르면 그 사이 다른 실행이 반영한 것이므로 전체를 롤백한다.
        markSettledConditional(batch, pending.stream().map(Transaction::getId).toList());
        for (Long accountId : accountIds)
            applySuccess(batch, locked.get(accountId), byAccount.get(accountId), netByAccount.get(accountId));
        return Result.ok();
    }


    /**
     * 단독 거래 청크 처리: 여러 계좌를 한 DB 트랜잭션으로 정산한다.
     * 계좌별로 잔액을 시뮬레이션해 부족한 계좌만 보류하므로 부분 실패 격리는 계좌 단위와 같다.
     * 이체 거래(transferId 있거나 이체 유형)는 여기서 반영하지 않는다. 쌍 검증 경로(process)로만 간다.
     */
    @Transactional
    public Result processStandaloneChunk(Long batchId, Map<Long, List<Long>> transactionIdsByAccount) {
        SettlementBatch batch = batches.findById(batchId).orElseThrow();
        List<Long> allIds = transactionIdsByAccount.values().stream().flatMap(List::stream).toList();
        List<Transaction> candidates = loadByIds(allIds).stream()
                .filter(t -> t.getStatus() == TransactionStatus.PENDING
                        && !t.isTransferLeg() && !t.isOrphanTransferLeg()).toList();
        if (candidates.isEmpty()) return Result.ok();

        List<Long> lockAccountIds = candidates.stream().map(t -> t.getAccount().getId())
                .distinct().sorted().toList();
        // 계좌 잠금과 기존 entry 조회를 청크 단위 일괄 쿼리로 한다(계좌마다 쿼리하면 그게 병목이었다)
        Map<Long, Account> locked = lockAccounts(lockAccountIds);

        // 동시 배치가 먼저 반영한 거래는 잠금 후 재조회에서 걸러 이중 반영을 막는다.
        Set<Long> stillPending = stillPendingIds(candidates.stream().map(Transaction::getId).toList());
        List<Transaction> pending = candidates.stream()
                .filter(t -> stillPending.contains(t.getId())).toList();
        if (pending.isEmpty()) return Result.ok();

        Map<Long, List<Transaction>> byAccount = pending.stream()
                .collect(Collectors.groupingBy(t -> t.getAccount().getId()));
        List<Long> accountIds = byAccount.keySet().stream().sorted().toList();
        Map<Long, SettlementEntry> entryByAccount = new HashMap<>();
        for (List<Long> slice : slices(accountIds))
            entries.findByBatchIdAndAccountIdIn(batchId, slice)
                    .forEach(e -> entryByAccount.put(e.getAccount().getId(), e));

        // 먼저 계좌별 성공/실패를 결정만 하고, 잔액 반영은 조건부 전이 뒤에 한다.
        List<Long> failed = new ArrayList<>();
        Map<Long, Long> netByAccount = new HashMap<>();
        List<Long> settledTxIds = new ArrayList<>();
        for (Long accountId : accountIds) {
            Account account = locked.get(accountId);
            List<Transaction> txs = byAccount.get(accountId);
            long net = txs.stream().mapToLong(Transaction::signedAmount).reduce(0L, Math::addExact);
            netByAccount.put(accountId, net);
            if (wouldGoNegative(account.getBalance(), net)) failed.add(accountId);
            else txs.forEach(t -> settledTxIds.add(t.getId()));
        }
        if (!settledTxIds.isEmpty()) markSettledConditional(batch, settledTxIds);

        for (Long accountId : accountIds) {
            Account account = locked.get(accountId);
            SettlementEntry entry = entryByAccount.computeIfAbsent(accountId,
                    id -> new SettlementEntry(batch, account));
            List<Transaction> txs = byAccount.get(accountId);
            long net = netByAccount.get(accountId);
            if (failed.contains(accountId)) {
                entry.recordFailure(account.getBalance(), new InsufficientBalanceException(
                        account.getAccountNumber(), account.getBalance(), net).getMessage(), clock.instant());
            } else {
                long before = account.getBalance();
                account.applyNet(net);
                txs.forEach(t -> t.markSettled(batch));
                entry.recordSuccess(net, txs.size(), before, account.getBalance());
            }
            entries.save(entry);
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
        entry.recordFailure(account.getBalance(), reason, clock.instant());
        entries.save(entry);
    }

    /**
     * 이체 단위 검증.
     * - transferId 없는 이체 거래는 상대 쌍을 확인할 수 없어 보류한다(한쪽만 반영하면 돈이 생기거나 사라진다).
     * - transferId가 있는 거래가 섞여 있으면 정확히 OUT 1건 + IN 1건, 금액 동일, 서로 다른 계좌여야 한다.
     * - 단독 입출금 단위는 검증 대상이 아니다.
     */
    private String validateTransferPair(List<Transaction> pending) {
        Optional<Transaction> orphan = pending.stream()
                .filter(Transaction::isOrphanTransferLeg).findFirst();
        if (orphan.isPresent())
            return "transferId 없는 이체 거래는 상대 쌍을 확인할 수 없어 보류됨 (거래 키 "
                    + orphan.get().getTransactionKey() + ")";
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

    /** id 목록을 IN 상한 단위로 나눠 거래 엔티티를 읽는다. */
    private List<Transaction> loadByIds(List<Long> ids) {
        List<Long> distinct = ids.stream().distinct().toList();
        List<Transaction> loaded = new ArrayList<>(distinct.size());
        for (List<Long> slice : slices(distinct)) loaded.addAll(transactions.findAllById(slice));
        return loaded;
    }

    /** 계좌를 id 오름차순으로 일괄 잠근다(IN 상한 단위 분할, 전체 순서는 오름차순 유지). */
    private Map<Long, Account> lockAccounts(List<Long> sortedAccountIds) {
        Map<Long, Account> locked = new LinkedHashMap<>();
        for (List<Long> slice : slices(sortedAccountIds))
            accounts.findAllByIdForUpdate(slice).forEach(a -> locked.put(a.getId(), a));
        return locked;
    }

    /** DB 기준 현재 PENDING인 거래 id 집합. 영속성 컨텍스트의 낡은 상태를 우회한다. */
    private Set<Long> stillPendingIds(List<Long> ids) {
        Set<Long> pending = new HashSet<>();
        for (List<Long> slice : slices(ids))
            transactions.findStatusesByIds(slice).stream()
                    .filter(v -> v.getStatus() == TransactionStatus.PENDING)
                    .forEach(v -> pending.add(v.getId()));
        return pending;
    }

    /**
     * PENDING 조건부 UPDATE로 거래를 SETTLED로 전이시키고 갱신 건수를 검사한다.
     * 기대와 다르면 다른 실행이 먼저 반영한 것이므로 예외로 단위 전체를 롤백한다.
     */
    private void markSettledConditional(SettlementBatch batch, List<Long> ids) {
        int updated = 0;
        for (List<Long> slice : slices(ids))
            updated += transactions.markSettledBulk(slice, batch,
                    TransactionStatus.SETTLED, TransactionStatus.PENDING);
        if (updated != ids.size())
            throw new IllegalStateException("정산 중 거래 상태가 바뀌어 단위를 롤백합니다: 기대 "
                    + ids.size() + "건, 실제 " + updated + "건");
    }

    private static boolean wouldGoNegative(long balance, long net) {
        try {
            return Math.addExact(balance, net) < 0;
        } catch (ArithmeticException overflow) {
            return net < 0; // 양수 방향 오버플로는 잔액 부족이 아니다(반영 단계에서 드러난다)
        }
    }

    static <T> List<List<T>> slices(List<T> list) {
        List<List<T>> result = new ArrayList<>();
        for (int from = 0; from < list.size(); from += IN_LIMIT)
            result.add(list.subList(from, Math.min(from + IN_LIMIT, list.size())));
        return result;
    }
}
