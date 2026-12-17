package com.banksettlement;
import com.banksettlement.application.*;
import com.banksettlement.domain.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import static org.assertj.core.api.Assertions.*;

/** 이체 한도 경계 검증. 작은 한도로 설정해 경계값을 직접 찔러본다. */
@SpringBootTest
@TestPropertySource(properties = {
        "transfer.limits.per-transaction=30000",
        "transfer.limits.daily=50000",
        "transfer.risk.high-amount-threshold=100000000",
        "transfer.risk.rapid-count-threshold=100"})
class TransferLimitTest extends SettlementTestSupport {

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
}
