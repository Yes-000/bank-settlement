package com.banksettlement;
import com.banksettlement.application.*;
import com.banksettlement.domain.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import java.time.LocalDate;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
class ReversalTest extends SettlementTestSupport {

    @Test @DisplayName("역분개하면 잔액이 원복되고 원래 entry/거래 기록은 그대로 남는다")
    void reversalRestoresBalancesAndPreservesRecords() {
        Account sender = open(100_000);
        Account receiver = open(0);
        collect("dep", sender, TransactionType.DEPOSIT, 10_000);
        collectTransfer("out", sender, TransactionType.TRANSFER_OUT, 30_000, "tr-r1");
        collectTransfer("in", receiver, TransactionType.TRANSFER_IN, 30_000, "tr-r1");
        SettlementBatch batch = settlementService.create("REV" + suffix, DAY, "tester");
        settlementService.execute(batch.getId(), "tester");
        assertThat(balanceOf(sender)).isEqualTo(80_000);
        assertThat(balanceOf(receiver)).isEqualTo(30_000);

        SettlementBatch reversed = settlementService.reverse(batch.getId(), "operator-kim", "영업일 착오로 취소");

        assertThat(reversed.getStatus()).isEqualTo(SettlementStatus.REVERSED);
        assertThat(reversed.getReversedBy()).isEqualTo("operator-kim");
        assertThat(balanceOf(sender)).isEqualTo(100_000);
        assertThat(balanceOf(receiver)).isEqualTo(0);
        // 원래 기록 보존: entry 순액과 거래 상태는 역분개 전과 같다
        assertThat(settlementService.entriesOf(batch.getId()))
                .extracting(SettlementEntry::getNetAmount).containsExactlyInAnyOrder(-20_000L, 30_000L);
        assertThat(statusOf("dep")).isEqualTo(TransactionStatus.SETTLED);
        assertThat(statusOf("out")).isEqualTo(TransactionStatus.SETTLED);
        // 반대 분개가 따로 남고, 원본 + 역분개 = 0 이 대사에서도 검증된다
        assertThat(settlementService.reversalEntriesOf(batch.getId()))
                .extracting(ReversalEntry::getNetAmount).containsExactlyInAnyOrder(20_000L, -30_000L);
        ReconciliationService.Report report = reconciliationService.reconcile(batch.getId());
        assertThat(report.balanced()).isTrue();
        assertThat(report.reversed()).isTrue();
        assertThat(report.entryTotalNetAmount() + report.reversalTotalNetAmount()).isZero();
        assertThat(auditLogs.findAllByOrderByIdDesc())
                .anyMatch(a -> a.getAction().equals("SETTLEMENT_REVERSED") && a.getActor().equals("operator-kim"));
    }

    @Test @DisplayName("역분개를 두 번 해도 잔액은 한 번만 원복된다(멱등성)")
    void reversalIsIdempotent() {
        Account account = open(100_000);
        collect("dep", account, TransactionType.DEPOSIT, 50_000);
        SettlementBatch batch = settlementService.create("REV-IDEM" + suffix, DAY, "tester");
        settlementService.execute(batch.getId(), "tester");
        assertThat(balanceOf(account)).isEqualTo(150_000);

        settlementService.reverse(batch.getId(), "tester", "취소");
        SettlementBatch again = settlementService.reverse(batch.getId(), "tester", "취소 재시도");

        assertThat(again.getStatus()).isEqualTo(SettlementStatus.REVERSED);
        assertThat(balanceOf(account)).isEqualTo(100_000);
        assertThat(reversalRepo.countByBatchId(batch.getId())).isEqualTo(1);
    }

    @Test @DisplayName("정산 후 돈이 빠져나가 잔액이 부족하면 부분 역분개 없이 전체가 거부된다")
    void reversalRejectedWhenBalanceAlreadySpent() {
        Account account = open(100_000);
        collect("dep", account, TransactionType.DEPOSIT, 50_000);
        SettlementBatch batch = settlementService.create("REV-SPENT" + suffix, DAY, "tester");
        settlementService.execute(batch.getId(), "tester"); // 잔액 150,000

        LocalDate nextDay = DAY.plusDays(1);
        transactionService.collect("wd" + suffix, account.getId(), TransactionType.WITHDRAWAL, 140_000, nextDay, "tester");
        SettlementBatch nextBatch = settlementService.create("REV-NEXT" + suffix, nextDay, "tester");
        settlementService.execute(nextBatch.getId(), "tester"); // 잔액 10,000

        assertThatThrownBy(() -> settlementService.reverse(batch.getId(), "tester", "취소"))
                .isInstanceOf(ReversalRejectedException.class);
        // 거부됐으므로 상태와 잔액, 역분개 기록 모두 그대로다
        assertThat(settlementService.get(batch.getId()).getStatus()).isEqualTo(SettlementStatus.COMPLETED);
        assertThat(balanceOf(account)).isEqualTo(10_000);
        assertThat(reversalRepo.countByBatchId(batch.getId())).isZero();

        // 잔액을 확보하면 다시 시도할 수 있다
        LocalDate thirdDay = DAY.plusDays(2);
        transactionService.collect("dep2" + suffix, account.getId(), TransactionType.DEPOSIT, 100_000, thirdDay, "tester");
        SettlementBatch thirdBatch = settlementService.create("REV-THIRD" + suffix, thirdDay, "tester");
        settlementService.execute(thirdBatch.getId(), "tester"); // 잔액 110,000
        settlementService.reverse(batch.getId(), "tester", "취소 재시도");
        assertThat(balanceOf(account)).isEqualTo(60_000);
    }

    @Test @DisplayName("부분 실패 배치는 역분개할 수 없고, 역분개된 배치는 다시 실행할 수 없다")
    void reversalStateGuards() {
        Account short_ = open(10_000);
        collect("wd", short_, TransactionType.WITHDRAWAL, 50_000);
        SettlementBatch partial = settlementService.create("REV-PARTIAL" + suffix, DAY, "tester");
        settlementService.execute(partial.getId(), "tester");
        assertThatThrownBy(() -> settlementService.reverse(partial.getId(), "tester", "취소"))
                .isInstanceOf(IllegalStateException.class);

        Account account = open(100_000);
        collect("dep", account, TransactionType.DEPOSIT, 10_000);
        // 부분 실패 배치의 PENDING 거래가 섞이지 않도록 다음 영업일로 정산한다
        LocalDate nextDay = DAY.plusDays(1);
        transactionService.collect("dep-next" + suffix, account.getId(), TransactionType.DEPOSIT, 5_000, nextDay, "tester");
        SettlementBatch batch = settlementService.create("REV-GUARD" + suffix, nextDay, "tester");
        settlementService.execute(batch.getId(), "tester");
        settlementService.reverse(batch.getId(), "tester", "취소");
        assertThatThrownBy(() -> settlementService.execute(batch.getId(), "tester"))
                .isInstanceOf(IllegalStateException.class);
    }
}
