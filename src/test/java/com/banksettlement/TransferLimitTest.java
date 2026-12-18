package com.banksettlement;
import com.banksettlement.application.*;
import com.banksettlement.domain.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.when;

/** 이체 한도 경계 검증. 작은 한도로 설정해 경계값을 직접 찔러본다. */
@SpringBootTest
@TestPropertySource(properties = {
        "transfer.limits.per-transaction=30000",
        "transfer.limits.daily=50000",
        "transfer.risk.high-amount-threshold=100000000",
        "transfer.risk.rapid-count-threshold=100"})
class TransferLimitTest extends SettlementTestSupport {
    /** 자정 리셋 경계를 검증하려고 Clock 빈을 고정 가능한 목으로 교체한다. */
    @MockitoBean Clock clock;
    private final AtomicReference<Instant> now =
            new AtomicReference<>(Instant.parse("2026-12-17T03:00:00Z")); // 12:00 KST

    @BeforeEach void fixClock() {
        now.set(Instant.parse("2026-12-17T03:00:00Z"));
        when(clock.instant()).thenAnswer(invocation -> now.get());
    }

    @Test @DisplayName("1회 한도와 같은 금액은 되고, 1원 넘으면 거부된다")
    void perTransactionLimitBoundary() {
        Account from = open(1_000_000);
        Account to = open(0);

        transferService.transfer("key-limit-ok" + suffix, from.getId(), to.getId(), 30_000, "tester", null);
        assertThat(balanceOf(to)).isEqualTo(30_000);

        assertThatThrownBy(() -> transferService.transfer(
                "key-limit-over" + suffix, from.getId(), to.getId(), 30_001, "tester", null))
                .isInstanceOf(TransferLimitExceededException.class)
                .hasMessageContaining("1회 이체 한도");
        assertThat(balanceOf(from)).isEqualTo(970_000);
    }

    @Test @DisplayName("1일 누적 한도는 경계까지 되고, 넘는 순간 남은 한도를 알려주며 거부된다")
    void dailyLimitBoundary() {
        Account from = open(1_000_000);
        Account to = open(0);

        transferService.transfer("key-daily-1" + suffix, from.getId(), to.getId(), 30_000, "tester", null);
        transferService.transfer("key-daily-2" + suffix, from.getId(), to.getId(), 20_000, "tester", null);
        assertThat(balanceOf(to)).isEqualTo(50_000); // 누적 한도 50,000 정확히 도달

        assertThatThrownBy(() -> transferService.transfer(
                "key-daily-3" + suffix, from.getId(), to.getId(), 1, "tester", null))
                .isInstanceOf(TransferLimitExceededException.class)
                .hasMessageContaining("1일 이체 한도")
                .hasMessageContaining("남은 한도 0원");
        assertThat(balanceOf(from)).isEqualTo(950_000);
        assertThat(transferRepo.count()).isEqualTo(2);
    }

    @Test @DisplayName("한도는 보내는 계좌 기준이라 받는 계좌가 달라도 누적된다")
    void dailyLimitAccumulatesAcrossRecipients() {
        Account from = open(1_000_000);
        Account toA = open(0);
        Account toB = open(0);

        transferService.transfer("key-acc-a" + suffix, from.getId(), toA.getId(), 30_000, "tester", null);
        assertThatThrownBy(() -> transferService.transfer(
                "key-acc-b" + suffix, from.getId(), toB.getId(), 30_000, "tester", null))
                .isInstanceOf(TransferLimitExceededException.class)
                .hasMessageContaining("남은 한도 20000원");
    }

    @Test @DisplayName("합치면 1일 한도를 넘는 동시 이체 둘 중 한쪽만 성공한다")
    void concurrentTransfersCannotTogetherExceedDailyLimit() throws Exception {
        Account from = open(1_000_000);
        Account toA = open(0);
        Account toB = open(0);

        // 각각 30,000원이라 단독으로는 1회 한도 안이지만 합치면 1일 한도 50,000원을 넘는다.
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ConcurrentLinkedQueue<Object> outcomes = new ConcurrentLinkedQueue<>();
        try {
            for (Account to : List.of(toA, toB)) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        if (!start.await(10, TimeUnit.SECONDS))
                            throw new IllegalStateException("시작 게이트 타임아웃");
                        outcomes.add(transferService.transfer(
                                "key-race-limit-" + to.getId() + suffix,
                                from.getId(), to.getId(), 30_000, "tester", null));
                    } catch (Throwable t) {
                        outcomes.add(t);
                    }
                });
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(outcomes).filteredOn(o -> o instanceof TransferExecutor.Result).hasSize(1);
        assertThat(outcomes).filteredOn(o -> o instanceof Throwable)
                .singleElement().isInstanceOf(TransferLimitExceededException.class);
        assertThat(balanceOf(toA) + balanceOf(toB)).isEqualTo(30_000);
        assertThat(balanceOf(from)).isEqualTo(970_000);
        assertThat(transferRepo.count()).isEqualTo(1);
    }

    @Test @DisplayName("1일 한도는 Asia/Seoul 자정에 리셋된다(고정 Clock 경계 검증)")
    void dailyLimitResetsAtSeoulMidnight() {
        Account from = open(1_000_000);
        Account to = open(0);

        // 2026-12-17 23:59 KST: 그날 한도를 정확히 채운다.
        now.set(Instant.parse("2026-12-17T14:59:00Z"));
        transferService.transfer("key-midnight-1" + suffix, from.getId(), to.getId(),
                30_000, "tester", null);
        transferService.transfer("key-midnight-2" + suffix, from.getId(), to.getId(),
                20_000, "tester", null);
        assertThatThrownBy(() -> transferService.transfer("key-midnight-3" + suffix,
                from.getId(), to.getId(), 1, "tester", null))
                .isInstanceOf(TransferLimitExceededException.class);
        assertThat(transferService.limitStatus(from.getId()).date())
                .isEqualTo(LocalDate.of(2026, 12, 17));
        assertThat(transferService.limitStatus(from.getId()).remainingToday()).isZero();

        // 2026-12-18 00:01 KST: 날짜가 바뀌어 한도가 리셋된다.
        now.set(Instant.parse("2026-12-17T15:01:00Z"));
        assertThat(transferService.limitStatus(from.getId()).date())
                .isEqualTo(LocalDate.of(2026, 12, 18));
        assertThat(transferService.limitStatus(from.getId()).usedToday()).isZero();
        transferService.transfer("key-midnight-4" + suffix, from.getId(), to.getId(),
                30_000, "tester", null);
        assertThat(balanceOf(to)).isEqualTo(80_000);
        assertThat(transferService.limitStatus(from.getId()).usedToday()).isEqualTo(30_000);
    }
}
