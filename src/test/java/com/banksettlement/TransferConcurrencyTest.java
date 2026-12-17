package com.banksettlement;
import com.banksettlement.application.*;
import com.banksettlement.domain.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;

/**
 * 실시간 이체 동시성 검증.
 * 순차 멱등성만으로는 "버튼을 동시에 두 번 누르면", "같은 계좌에서 동시에 빼면"을 보장할 수 없어서
 * 시작 게이트로 스레드들을 같은 순간에 풀어 실제로 경합시킨다.
 */
@SpringBootTest
class TransferConcurrencyTest extends SettlementTestSupport {

    private List<Object> runConcurrently(int threads, Callable<TransferExecutor.Result> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Object>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                try {
                    return (Object) task.call();
                } catch (Exception e) {
                    return e;
                }
            }));
        }
        ready.await();
        start.countDown();
        List<Object> results = new ArrayList<>();
        for (Future<Object> f : futures) results.add(f.get(60, TimeUnit.SECONDS));
        pool.shutdownNow();
        return results;
    }

    @Test @DisplayName("같은 멱등성 키를 8개 스레드가 동시에 보내도 한 번만 반영된다")
    void concurrentSameKeyAppliesOnce() throws Exception {
        Account from = open(200_000);
        Account to = open(0);

        List<Object> results = runConcurrently(8, () -> transferService.transfer(
                "key-concurrent" + suffix, from.getId(), to.getId(), 30_000, "tester", null));

        assertThat(results).allMatch(r -> r instanceof TransferExecutor.Result);
        long created = results.stream()
                .filter(r -> r instanceof TransferExecutor.Result res && !res.replayed()).count();
        assertThat(created).isEqualTo(1); // 나머지는 전부 기존 결과 재전송
        assertThat(balanceOf(from)).isEqualTo(170_000);
        assertThat(balanceOf(to)).isEqualTo(30_000);
        assertThat(transferRepo.count()).isEqualTo(1);
        assertThat(outboxRepo.count()).isEqualTo(1);
    }

    @Test @DisplayName("같은 계좌에서 동시 출금해도 잔액이 음수가 되지 않고 가능한 만큼만 성공한다")
    void concurrentWithdrawalsNeverNegative() throws Exception {
        Account from = open(100_000);
        Account to = open(0);
        java.util.concurrent.atomic.AtomicInteger sequence = new java.util.concurrent.atomic.AtomicInteger();

        // 30,000원씩 10건 동시 시도: 잔액 100,000으로는 3건만 가능하다
        List<Object> results = runConcurrently(10, () -> transferService.transfer(
                "key-race-" + sequence.incrementAndGet() + suffix,
                from.getId(), to.getId(), 30_000, "tester", null));

        long succeeded = results.stream().filter(r -> r instanceof TransferExecutor.Result).count();
        long rejected = results.stream().filter(r -> r instanceof InsufficientBalanceException).count();
        assertThat(succeeded).isEqualTo(3);
        assertThat(rejected).isEqualTo(7);
        assertThat(balanceOf(from)).isEqualTo(10_000);
        assertThat(balanceOf(to)).isEqualTo(90_000);
        assertThat(transferRepo.count()).isEqualTo(3);
    }

    @Test @DisplayName("서로 반대 방향 동시 이체도 교착 없이 전부 반영된다")
    void concurrentOppositeDirectionsNoDeadlock() throws Exception {
        Account a = open(1_000_000);
        Account b = open(1_000_000);
        java.util.concurrent.atomic.AtomicInteger sequence = new java.util.concurrent.atomic.AtomicInteger();

        List<Object> results = runConcurrently(10, () -> {
            int n = sequence.incrementAndGet();
            return n % 2 == 0
                    ? transferService.transfer("key-opp-" + n + suffix, a.getId(), b.getId(), 10_000, "tester", null)
                    : transferService.transfer("key-opp-" + n + suffix, b.getId(), a.getId(), 10_000, "tester", null);
        });

        assertThat(results).allMatch(r -> r instanceof TransferExecutor.Result);
        assertThat(balanceOf(a)).isEqualTo(1_000_000); // 5건씩 주고받아 순액 0
        assertThat(balanceOf(b)).isEqualTo(1_000_000);
    }
}
