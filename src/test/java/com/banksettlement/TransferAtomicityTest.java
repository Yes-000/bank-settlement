package com.banksettlement;
import com.banksettlement.domain.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
class TransferAtomicityTest extends SettlementTestSupport {

    @Test @DisplayName("이체 쌍은 둘 다 정산된다")
    void transferPairSettlesBothSides() {
        Account sender = open(100_000);
        Account receiver = open(0);
        collectTransfer("out", sender, TransactionType.TRANSFER_OUT, 30_000, "tr-1");
        collectTransfer("in", receiver, TransactionType.TRANSFER_IN, 30_000, "tr-1");
        SettlementBatch batch = settlementService.create("TR-OK" + suffix, DAY, "tester");

        SettlementBatch result = settlementService.execute(batch.getId(), "tester");

        assertThat(result.getStatus()).isEqualTo(SettlementStatus.COMPLETED);
        assertThat(balanceOf(sender)).isEqualTo(70_000);
        assertThat(balanceOf(receiver)).isEqualTo(30_000);
        assertThat(reconciliationService.reconcile(batch.getId()).balanced()).isTrue();
    }

    @Test @DisplayName("보내는 쪽 잔액 부족이면 받는 쪽도 반영되지 않고, 재처리하면 쌍이 함께 반영된다")
    void insufficientSenderHoldsBothSides() {
        Account sender = open(10_000);
        Account receiver = open(50_000);
        collect("recv-dep", receiver, TransactionType.DEPOSIT, 10_000); // 단독 거래는 먼저 반영된다
        collectTransfer("out", sender, TransactionType.TRANSFER_OUT, 30_000, "tr-2");
        collectTransfer("in", receiver, TransactionType.TRANSFER_IN, 30_000, "tr-2");
        SettlementBatch batch = settlementService.create("TR-SHORT" + suffix, DAY, "tester");

        SettlementBatch first = settlementService.execute(batch.getId(), "tester");

        assertThat(first.getStatus()).isEqualTo(SettlementStatus.PARTIALLY_FAILED);
        assertThat(balanceOf(sender)).isEqualTo(10_000);
        // 받는 쪽 단독 입금(+10,000)만 반영되고 이체 입금(+30,000)은 반영되지 않았다
        assertThat(balanceOf(receiver)).isEqualTo(60_000);
        assertThat(statusOf("out")).isEqualTo(TransactionStatus.PENDING);
        assertThat(statusOf("in")).isEqualTo(TransactionStatus.PENDING);
        // 부분 실패 상태에서도 entry 누적값과 정산 완료 거래 합계는 대사상 맞아야 한다
        assertThat(reconciliationService.reconcile(batch.getId()).balanced()).isTrue();

        collect("send-dep", sender, TransactionType.DEPOSIT, 50_000);
        SettlementBatch retried = settlementService.execute(batch.getId(), "tester");

        assertThat(retried.getStatus()).isEqualTo(SettlementStatus.COMPLETED);
        assertThat(balanceOf(sender)).isEqualTo(30_000);   // 10,000 + 50,000 - 30,000
        assertThat(balanceOf(receiver)).isEqualTo(90_000); // 50,000 + 10,000 + 30,000
        assertThat(reconciliationService.reconcile(batch.getId()).balanced()).isTrue();
    }

    @Test @DisplayName("상대 거래가 수집되지 않은 이체는 한쪽만 정산하지 않고 보류된다")
    void incompletePairIsHeld() {
        Account sender = open(100_000);
        Account receiver = open(0);
        collectTransfer("out", sender, TransactionType.TRANSFER_OUT, 30_000, "tr-3");
        SettlementBatch batch = settlementService.create("TR-HALF" + suffix, DAY, "tester");

        SettlementBatch first = settlementService.execute(batch.getId(), "tester");

        assertThat(first.getStatus()).isEqualTo(SettlementStatus.PARTIALLY_FAILED);
        assertThat(balanceOf(sender)).isEqualTo(100_000); // 출금만 먼저 나가지 않는다
        assertThat(statusOf("out")).isEqualTo(TransactionStatus.PENDING);
        assertThat(settlementService.entriesOf(batch.getId()).get(0).getFailureReason()).contains("상대 거래");

        collectTransfer("in", receiver, TransactionType.TRANSFER_IN, 30_000, "tr-3");
        SettlementBatch retried = settlementService.execute(batch.getId(), "tester");

        assertThat(retried.getStatus()).isEqualTo(SettlementStatus.COMPLETED);
        assertThat(balanceOf(sender)).isEqualTo(70_000);
        assertThat(balanceOf(receiver)).isEqualTo(30_000);
    }

    @Test @DisplayName("이체 쌍 금액이 서로 다르면 둘 다 보류된다")
    void amountMismatchPairIsHeld() {
        Account sender = open(100_000);
        Account receiver = open(0);
        collectTransfer("out", sender, TransactionType.TRANSFER_OUT, 30_000, "tr-4");
        collectTransfer("in", receiver, TransactionType.TRANSFER_IN, 29_000, "tr-4");
        SettlementBatch batch = settlementService.create("TR-MISMATCH" + suffix, DAY, "tester");

        SettlementBatch result = settlementService.execute(batch.getId(), "tester");

        assertThat(result.getStatus()).isEqualTo(SettlementStatus.PARTIALLY_FAILED);
        assertThat(balanceOf(sender)).isEqualTo(100_000);
        assertThat(balanceOf(receiver)).isEqualTo(0);
        assertThat(statusOf("out")).isEqualTo(TransactionStatus.PENDING);
        assertThat(statusOf("in")).isEqualTo(TransactionStatus.PENDING);
    }

    @Test @DisplayName("transferId는 이체 거래에만 붙일 수 있다")
    void transferIdOnlyForTransferTypes() {
        Account account = open(0);
        assertThatThrownBy(() -> transactionService.collect("bad" + suffix, account.getId(),
                TransactionType.DEPOSIT, 10_000, DAY, "tr-x" + suffix, "tester"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
