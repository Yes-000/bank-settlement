package com.banksettlement;
import com.banksettlement.application.*;
import com.banksettlement.config.TransferProperties;
import com.banksettlement.domain.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

/**
 * 아웃박스 발송 워커 검증: 선점 중복 방지, 실패 시 보존과 재시도, 한도 초과 시 FAILED 보존.
 * 발송 채널은 가짜 sender로 교체해 직접 조립한다.
 */
@SpringBootTest
class OutboxRelayTest extends SettlementTestSupport {
    @Autowired OutboxClaimer claimer;
    @Autowired Clock clock;

    private OutboxRelayService relayWith(NotificationSender sender, int maxAttempts) {
        TransferProperties properties = new TransferProperties(null, null,
                new TransferProperties.Outbox(maxAttempts, false, null));
        return new OutboxRelayService(claimer, outboxRepo, sender, properties, clock);
    }

    private OutboxEvent onlyEvent() {
        List<OutboxEvent> events = outboxRepo.findAll();
        assertThat(events).hasSize(1);
        return events.get(0);
    }

    private void makeTransfer() {
        Account from = open(200_000);
        Account to = open(0);
        transferService.transfer("key-outbox" + suffix, from.getId(), to.getId(), 30_000, "tester", null);
    }

    @Test @DisplayName("발송에 성공하면 SENT가 되고, 다시 돌려도 재발송하지 않는다")
    void sendsOnce() {
        makeTransfer();
        AtomicInteger sendCount = new AtomicInteger();
        OutboxRelayService relay = relayWith(event -> sendCount.incrementAndGet(), 5);

        OutboxRelayService.RelayResult first = relay.relayPending(10);
        assertThat(first.sent()).isEqualTo(1);
        assertThat(onlyEvent().getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(onlyEvent().getSentAt()).isNotNull();

        OutboxRelayService.RelayResult second = relay.relayPending(10);
        assertThat(second.claimed()).isZero();
        assertThat(sendCount.get()).isEqualTo(1);
    }

    @Test @DisplayName("발송 실패 시 이벤트는 사라지지 않고 PENDING으로 남아 재시도된다")
    void failureIsPreservedAndRetried() {
        makeTransfer();
        AtomicInteger attempts = new AtomicInteger();
        OutboxRelayService relay = relayWith(event -> {
            if (attempts.incrementAndGet() == 1) throw new RuntimeException("채널 장애");
        }, 5);

        OutboxRelayService.RelayResult first = relay.relayPending(10);
        assertThat(first.failed()).isEqualTo(1);
        OutboxEvent afterFailure = onlyEvent();
        assertThat(afterFailure.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(afterFailure.getAttemptCount()).isEqualTo(1);
        assertThat(afterFailure.getLastError()).contains("채널 장애");

        OutboxRelayService.RelayResult second = relay.relayPending(10);
        assertThat(second.sent()).isEqualTo(1);
        assertThat(onlyEvent().getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(attempts.get()).isEqualTo(2);
    }

    @Test @DisplayName("시도 한도를 넘기면 FAILED로 보존되고 더 이상 집어가지 않는다")
    void exhaustsAttemptsToFailed() {
        makeTransfer();
        OutboxRelayService relay = relayWith(event -> {
            throw new RuntimeException("계속 실패");
        }, 2);

        relay.relayPending(10);
        assertThat(onlyEvent().getStatus()).isEqualTo(OutboxStatus.PENDING);
        relay.relayPending(10);
        OutboxEvent failed = onlyEvent();
        assertThat(failed.getStatus()).isEqualTo(OutboxStatus.FAILED);
        assertThat(failed.getAttemptCount()).isEqualTo(2);

        OutboxRelayService.RelayResult third = relay.relayPending(10);
        assertThat(third.claimed()).isZero();
        assertThat(outboxRepo.count()).isEqualTo(1); // 지워지지 않고 남아 있다
    }

    @Test @DisplayName("워커 둘이 동시에 돌려도 선점한 쪽만 발송한다")
    void concurrentRelaySendsOnce() throws Exception {
        makeTransfer();
        AtomicInteger sendCount = new AtomicInteger();
        CountDownLatch sendStarted = new CountDownLatch(1);
        CountDownLatch releaseSend = new CountDownLatch(1);
        OutboxRelayService relay = relayWith(event -> {
            sendCount.incrementAndGet();
            sendStarted.countDown();
            try {
                // 발송 중인 동안 다른 워커가 같은 이벤트를 집어가지 못하는지 본다
                if (!releaseSend.await(10, TimeUnit.SECONDS)) throw new RuntimeException("timeout");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, 5);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<OutboxRelayService.RelayResult> first = pool.submit(() -> relay.relayPending(10));
        assertThat(sendStarted.await(10, TimeUnit.SECONDS)).isTrue();
        Future<OutboxRelayService.RelayResult> second = pool.submit(() -> relay.relayPending(10));
        OutboxRelayService.RelayResult secondResult = second.get(30, TimeUnit.SECONDS);
        releaseSend.countDown();
        OutboxRelayService.RelayResult firstResult = first.get(30, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertThat(secondResult.claimed()).isZero(); // SENDING이라 선점 실패
        assertThat(firstResult.sent()).isEqualTo(1);
        assertThat(sendCount.get()).isEqualTo(1);
        assertThat(onlyEvent().getStatus()).isEqualTo(OutboxStatus.SENT);
    }
}
