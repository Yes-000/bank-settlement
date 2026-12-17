package com.banksettlement;
import com.banksettlement.application.*;
import com.banksettlement.domain.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import java.time.LocalDate;
import static org.assertj.core.api.Assertions.*;

/**
 * 실시간 이체(제품 레이어) 검증.
 * 핵심은 멱등성(재전송해도 한 번만), 정산 배치와의 이중 반영 방지, 한도/플래그 기록이다.
 */
@SpringBootTest
@TestPropertySource(properties = {
        "transfer.risk.high-amount-threshold=50000",
        "transfer.risk.rapid-count-threshold=3",
        "transfer.risk.rapid-window=10m"})
class RealtimeTransferTest extends SettlementTestSupport {

    @Test @DisplayName("실시간 이체는 잔액을 즉시 반영하고 거래 행을 SETTLED·REALTIME으로 기록한다")
    void transferAppliesImmediately() {
        Account from = open(200_000);
        Account to = open(50_000);

        TransferExecutor.Result result = transferService.transfer(
                "key-1" + suffix, from.getId(), to.getId(), 30_000, "tester", "점심값");

        assertThat(result.replayed()).isFalse();
        assertThat(balanceOf(from)).isEqualTo(170_000);
        assertThat(balanceOf(to)).isEqualTo(80_000);
        assertThat(result.transfer().getFromBalanceAfter()).isEqualTo(170_000);
        assertThat(result.transfer().getToBalanceAfter()).isEqualTo(80_000);

        Transaction out = transactions.findByTransactionKey("rt-out:key-1" + suffix).orElseThrow();
        Transaction in = transactions.findByTransactionKey("rt-in:key-1" + suffix).orElseThrow();
        assertThat(out.getStatus()).isEqualTo(TransactionStatus.SETTLED);
        assertThat(out.getChannel()).isEqualTo(TransactionChannel.REALTIME);
        assertThat(out.getSettlementBatch()).isNull();
        assertThat(out.getBalanceAfter()).isEqualTo(170_000);
        assertThat(out.getCounterpartyAccount().getId()).isEqualTo(to.getId());
        assertThat(in.getBalanceAfter()).isEqualTo(80_000);

        // 알림 아웃박스 이벤트가 같은 트랜잭션에 기록됐다
        assertThat(outboxRepo.findByAggregateTypeAndAggregateIdAndEventType(
                "TRANSFER", result.transfer().getId(), "TRANSFER_COMPLETED"))
                .isPresent()
                .get().extracting(OutboxEvent::getStatus).isEqualTo(OutboxStatus.PENDING);
    }

    @Test @DisplayName("같은 멱등성 키 재전송은 한 번만 반영되고 기존 결과를 돌려준다")
    void idempotentReplay() {
        Account from = open(200_000);
        Account to = open(0);

        TransferExecutor.Result first = transferService.transfer(
                "key-replay" + suffix, from.getId(), to.getId(), 30_000, "tester", null);
        TransferExecutor.Result second = transferService.transfer(
                "key-replay" + suffix, from.getId(), to.getId(), 30_000, "tester", null);

        assertThat(second.replayed()).isTrue();
        assertThat(second.transfer().getId()).isEqualTo(first.transfer().getId());
        assertThat(balanceOf(from)).isEqualTo(170_000); // 두 번 반영되면 140,000
        assertThat(balanceOf(to)).isEqualTo(30_000);
        assertThat(transferRepo.count()).isEqualTo(1);
        assertThat(outboxRepo.count()).isEqualTo(1); // 알림 이벤트도 한 건만
    }

    @Test @DisplayName("같은 멱등성 키를 다른 금액으로 재사용하면 충돌로 거부한다")
    void idempotencyKeyReuseConflict() {
        Account from = open(200_000);
        Account to = open(0);
        transferService.transfer("key-conflict" + suffix, from.getId(), to.getId(), 30_000, "tester", null);

        assertThatThrownBy(() -> transferService.transfer(
                "key-conflict" + suffix, from.getId(), to.getId(), 40_000, "tester", null))
                .isInstanceOf(IdempotencyConflictException.class);
        assertThat(balanceOf(from)).isEqualTo(170_000);
    }

    @Test @DisplayName("잔액 부족·같은 계좌·금액 0 이체는 거부되고 아무것도 기록되지 않는다")
    void validationFailures() {
        Account from = open(10_000);
        Account to = open(0);

        assertThatThrownBy(() -> transferService.transfer(
                "key-poor" + suffix, from.getId(), to.getId(), 30_000, "tester", null))
                .isInstanceOf(InsufficientBalanceException.class);
        assertThatThrownBy(() -> transferService.transfer(
                "key-self" + suffix, from.getId(), from.getId(), 1_000, "tester", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> transferService.transfer(
                "key-zero" + suffix, from.getId(), to.getId(), 0, "tester", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> transferService.transfer(
                "key-ghost" + suffix, from.getId(), 999_999_999L, 1_000, "tester", null))
                .isInstanceOf(NotFoundException.class);

        assertThat(balanceOf(from)).isEqualTo(10_000);
        assertThat(balanceOf(to)).isEqualTo(0);
        assertThat(transferRepo.count()).isZero();
        assertThat(outboxRepo.count()).isZero();
    }

    @Test @DisplayName("실시간 이체는 밤 정산 배치에서 이중 반영되지 않고 대사에서도 검증된다")
    void realtimeNotDoubleSettled() {
        Account from = open(200_000);
        Account to = open(50_000);
        TransferExecutor.Result result = transferService.transfer(
                "key-batch" + suffix, from.getId(), to.getId(), 30_000, "tester", null);
        LocalDate businessDate = result.transfer().getBusinessDate();

        // 같은 영업일에 수집 거래도 하나 넣어 배치가 실제로 돌게 한다
        transactionService.collect("dep-batch" + suffix, to.getId(),
                TransactionType.DEPOSIT, 10_000, businessDate, "tester");
        SettlementBatch batch = settlementService.create("RT-DAILY" + suffix, businessDate, "tester");
        settlementService.execute(batch.getId(), "tester");

        // 실시간분 30,000은 다시 반영되지 않고, 수집 입금 10,000만 반영된다
        assertThat(balanceOf(from)).isEqualTo(170_000);
        assertThat(balanceOf(to)).isEqualTo(90_000);

        ReconciliationService.Report report = reconciliationService.reconcile(batch.getId());
        assertThat(report.balanced()).isTrue();
        assertThat(report.entryTotalNetAmount()).isEqualTo(10_000);
        assertThat(report.realtimeTransactionCount()).isEqualTo(2);
        assertThat(report.realtimeNetAmount()).isZero(); // 출금/입금 쌍의 순액
    }

    @Test @DisplayName("거래내역 커서 페이지네이션은 최신순으로 겹침 없이 이어진다")
    void historyCursorPagination() {
        Account from = open(1_000_000);
        Account to = open(0);
        for (int i = 1; i <= 5; i++)
            transferService.transfer("key-hist-" + i + suffix, from.getId(), to.getId(),
                    1_000L * i, "tester", null);
        collect("dep-hist", from, TransactionType.DEPOSIT, 7_000); // 수집 거래도 내역에 섞인다

        TransferService.HistoryPage first = transferService.history(from.getId(), null, 2);
        assertThat(first.items()).hasSize(2);
        assertThat(first.hasMore()).isTrue();
        // 최신순: 수집 입금이 가장 최근
        assertThat(first.items().get(0).getType()).isEqualTo(TransactionType.DEPOSIT);
        assertThat(first.items().get(1).getAmount()).isEqualTo(5_000);
        assertThat(first.items().get(1).getBalanceAfter()).isEqualTo(985_000);

        TransferService.HistoryPage second = transferService.history(from.getId(), first.nextCursor(), 2);
        assertThat(second.items()).extracting(Transaction::getAmount).containsExactly(4_000L, 3_000L);

        TransferService.HistoryPage third = transferService.history(from.getId(), second.nextCursor(), 2);
        assertThat(third.items()).extracting(Transaction::getAmount).containsExactly(2_000L, 1_000L);
        assertThat(third.hasMore()).isFalse();
        assertThat(third.nextCursor()).isNull();
    }

    @Test @DisplayName("고액 이체와 단시간 반복 이체는 차단 없이 플래그로 기록된다")
    void riskFlagsRecordedNotBlocked() {
        Account from = open(1_000_000);
        Account to = open(0);

        TransferExecutor.Result high = transferService.transfer(
                "key-high" + suffix, from.getId(), to.getId(), 60_000, "tester", null);
        assertThat(high.flaggedRules()).containsExactly(RiskRule.HIGH_AMOUNT);
        assertThat(balanceOf(to)).isEqualTo(60_000); // 막히지 않고 반영됐다

        // 기준: 10분 안에 3건 이상. 위 고액 1건 + 아래 2건째부터 반복 플래그가 붙는다
        TransferExecutor.Result second = transferService.transfer(
                "key-rapid-2" + suffix, from.getId(), to.getId(), 1_000, "tester", null);
        assertThat(second.flaggedRules()).isEmpty();
        TransferExecutor.Result third = transferService.transfer(
                "key-rapid-3" + suffix, from.getId(), to.getId(), 1_000, "tester", null);
        assertThat(third.flaggedRules()).containsExactly(RiskRule.RAPID_REPEAT);

        assertThat(transferService.riskFlags(from.getId(), 10))
                .extracting(TransferRiskFlag::getRule)
                .containsExactly(RiskRule.RAPID_REPEAT, RiskRule.HIGH_AMOUNT);
        assertThat(transferService.riskFlags(to.getId(), 10)).isEmpty();
    }
}
