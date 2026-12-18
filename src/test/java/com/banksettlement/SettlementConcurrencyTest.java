package com.banksettlement;
import com.banksettlement.application.*;
import com.banksettlement.domain.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;

/**
 * 동시 실행 경합 검증. 순차 재실행 멱등성만으로는 "두 요청이 동시에 들어오면"을 보장할 수 없어서,
 * 시작 게이트로 스레드들을 같은 순간에 풀어 실제로 경합시킨다.
 */
@SpringBootTest
class SettlementConcurrencyTest extends SettlementTestSupport {

    /** threads개 스레드가 동시에 task를 실행하고, 각 결과를 반환한다(예외는 결과에 담는다). */
    private List<Object> runConcurrently(int threads, Callable<SettlementBatch> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Object>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS))
                    return new IllegalStateException("시작 게이트 타임아웃");
                try {
                    return (Object) task.call();
                } catch (Exception e) {
                    return e;
                }
            }));
        }
        // (아래 게이트 해제는 타임아웃을 둬 테스트가 영원히 매달리지 않게 한다)
        assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
        start.countDown();
        List<Object> results = new ArrayList<>();
        for (Future<Object> f : futures) results.add(f.get(60, TimeUnit.SECONDS));
        pool.shutdownNow();
        return results;
    }

    @Test @DisplayName("같은 배치를 8개 스레드가 동시에 실행해도 잔액은 한 번만 반영된다")
    void concurrentExecuteAppliesOnce() throws Exception {
        int accountCount = 20;
        List<Account> accounts = new ArrayList<>();
        for (int i = 0; i < accountCount; i++) {
            Account account = open(100_000);
            collect("dep-" + i, account, TransactionType.DEPOSIT, 10_000);
            accounts.add(account);
        }
        SettlementBatch batch = settlementService.create("CONCURRENT" + suffix, DAY, "tester");

        List<Object> results = runConcurrently(8, () -> settlementService.execute(batch.getId(), "tester"));

        // 하나는 실행을 맡고, 나머지는 실행 중이라 거부(409)되거나 완료 후 결과를 돌려받는다
        long succeeded = results.stream().filter(r -> r instanceof SettlementBatch).count();
        assertThat(succeeded).isGreaterThanOrEqualTo(1);
        assertThat(results).allMatch(r -> r instanceof SettlementBatch
                || r instanceof SettlementAlreadyRunningException);
        for (Account account : accounts)
            assertThat(balanceOf(account)).isEqualTo(110_000); // 두 번 반영되면 120,000이 된다
        assertThat(settlementService.get(batch.getId()).getStatus()).isEqualTo(SettlementStatus.COMPLETED);
        assertThat(settlementService.entriesOf(batch.getId())).hasSize(accountCount);
        assertThat(reconciliationService.reconcile(batch.getId()).balanced()).isTrue();
    }

    @Test @DisplayName("같은 배치를 4개 스레드가 동시에 역분개해도 잔액은 한 번만 원복된다")
    void concurrentReverseAppliesOnce() throws Exception {
        Account account = open(100_000);
        collect("dep", account, TransactionType.DEPOSIT, 50_000);
        SettlementBatch batch = settlementService.create("CONCURRENT-REV" + suffix, DAY, "tester");
        settlementService.execute(batch.getId(), "tester");
        assertThat(balanceOf(account)).isEqualTo(150_000);

        List<Object> results = runConcurrently(4,
                () -> settlementService.reverse(batch.getId(), "tester", "동시 취소"));

        assertThat(results).allMatch(r -> r instanceof SettlementBatch b
                && b.getStatus() == SettlementStatus.REVERSED);
        assertThat(balanceOf(account)).isEqualTo(100_000); // 두 번 원복되면 50,000이 된다
        assertThat(reversalRepo.countByBatchId(batch.getId())).isEqualTo(1);
    }

    @Test @DisplayName("키만 다른 두 배치가 같은 영업일을 동시 정산해도 이체 쌍과 단독 거래는 한 번만 반영된다")
    void concurrentBatchesApplyTransferOnce() throws Exception {
        Account sender = open(100_000);
        Account receiver = open(0);
        collect("recv-dep", receiver, TransactionType.DEPOSIT, 10_000);
        collectTransfer("out", sender, TransactionType.TRANSFER_OUT, 30_000, "tr-concurrent");
        collectTransfer("in", receiver, TransactionType.TRANSFER_IN, 30_000, "tr-concurrent");
        SettlementBatch batchA = settlementService.create("CONCURRENT-A" + suffix, DAY, "tester");
        SettlementBatch batchB = settlementService.create("CONCURRENT-B" + suffix, DAY, "tester");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<Object> executeA = () -> {
            ready.countDown();
            if (!start.await(10, TimeUnit.SECONDS)) return new IllegalStateException("시작 게이트 타임아웃");
            try { return settlementService.execute(batchA.getId(), "tester"); }
            catch (Exception e) { return e; }
        };
        Callable<Object> executeB = () -> {
            ready.countDown();
            if (!start.await(10, TimeUnit.SECONDS)) return new IllegalStateException("시작 게이트 타임아웃");
            try { return settlementService.execute(batchB.getId(), "tester"); }
            catch (Exception e) { return e; }
        };
        Future<Object> futureA = pool.submit(executeA);
        Future<Object> futureB = pool.submit(executeB);
        assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
        start.countDown();
        Object resultA = futureA.get(60, TimeUnit.SECONDS);
        Object resultB = futureB.get(60, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertThat(resultA).isInstanceOf(SettlementBatch.class);
        assertThat(resultB).isInstanceOf(SettlementBatch.class);
        assertThat(settlementService.get(batchA.getId()).getStatus()).isEqualTo(SettlementStatus.COMPLETED);
        assertThat(settlementService.get(batchB.getId()).getStatus()).isEqualTo(SettlementStatus.COMPLETED);
        // 두 번 반영되면 sender 40,000 / receiver 80,000이 된다
        assertThat(balanceOf(sender)).isEqualTo(70_000);
        assertThat(balanceOf(receiver)).isEqualTo(40_000);
        assertThat(statusOf("out")).isEqualTo(TransactionStatus.SETTLED);
        assertThat(statusOf("in")).isEqualTo(TransactionStatus.SETTLED);
        long entryNetTotal = settlementService.entriesOf(batchA.getId()).stream()
                .mapToLong(SettlementEntry::getNetAmount).sum()
                + settlementService.entriesOf(batchB.getId()).stream()
                .mapToLong(SettlementEntry::getNetAmount).sum();
        assertThat(entryNetTotal).isEqualTo(10_000); // 입금 10,000 + 이체 쌍 순액 0
        assertThat(reconciliationService.reconcile(batchA.getId()).balanced()).isTrue();
        assertThat(reconciliationService.reconcile(batchB.getId()).balanced()).isTrue();
    }
}
