package com.banksettlement;
import com.banksettlement.domain.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import java.time.LocalDate;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;

/** 영업일 캘린더 검증. 2026-12-17은 목요일, 19일은 토요일, 25일은 성탄절(금, 테스트 설정 공휴일). */
@SpringBootTest
class BusinessCalendarTest extends SettlementTestSupport {

    @Test @DisplayName("주말과 공휴일은 영업일이 아니고, 이월은 다음 영업일로 간다")
    void calendarRules() {
        BusinessCalendar calendar = new BusinessCalendar(Set.of(LocalDate.of(2026, 12, 25)));
        assertThat(calendar.isBusinessDay(LocalDate.of(2026, 12, 17))).isTrue();  // 목
        assertThat(calendar.isBusinessDay(LocalDate.of(2026, 12, 19))).isFalse(); // 토
        assertThat(calendar.isBusinessDay(LocalDate.of(2026, 12, 20))).isFalse(); // 일
        assertThat(calendar.isBusinessDay(LocalDate.of(2026, 12, 25))).isFalse(); // 성탄절
        // 영업일은 그대로
        assertThat(calendar.rollForward(LocalDate.of(2026, 12, 17))).isEqualTo(LocalDate.of(2026, 12, 17));
        // 토요일 -> 월요일
        assertThat(calendar.rollForward(LocalDate.of(2026, 12, 19))).isEqualTo(LocalDate.of(2026, 12, 21));
        // 금요일 공휴일 -> 주말 건너 월요일
        assertThat(calendar.rollForward(LocalDate.of(2026, 12, 25))).isEqualTo(LocalDate.of(2026, 12, 28));
        assertThat(calendar.nextBusinessDay(LocalDate.of(2026, 12, 18))).isEqualTo(LocalDate.of(2026, 12, 21));
    }

    @Test @DisplayName("주말에 수집된 거래는 다음 영업일로 이월돼 그날 정산된다")
    void weekendTransactionRollsToMonday() {
        Account account = open(100_000);
        LocalDate saturday = LocalDate.of(2026, 12, 19);
        LocalDate monday = LocalDate.of(2026, 12, 21);
        transactionService.collect("weekend" + suffix, account.getId(),
                TransactionType.DEPOSIT, 10_000, saturday, "tester");

        Transaction tx = transactions.findByTransactionKey("weekend" + suffix).orElseThrow();
        assertThat(tx.getBusinessDate()).isEqualTo(monday);
        assertThat(tx.getRequestedDate()).isEqualTo(saturday);

        // 배치도 토요일 날짜로 만들면 월요일로 이월돼 같은 날을 가리킨다
        SettlementBatch batch = settlementService.create("WEEKEND" + suffix, saturday, "tester");
        assertThat(batch.getBusinessDate()).isEqualTo(monday);
        settlementService.execute(batch.getId(), "tester");
        assertThat(balanceOf(account)).isEqualTo(110_000);
    }

    @Test @DisplayName("공휴일에 수집된 거래는 주말을 건너 다음 영업일로 이월된다")
    void holidayTransactionRollsForward() {
        Account account = open(100_000);
        transactionService.collect("holiday" + suffix, account.getId(),
                TransactionType.DEPOSIT, 10_000, LocalDate.of(2026, 12, 25), "tester");
        Transaction tx = transactions.findByTransactionKey("holiday" + suffix).orElseThrow();
        assertThat(tx.getBusinessDate()).isEqualTo(LocalDate.of(2026, 12, 28));
        assertThat(tx.getRequestedDate()).isEqualTo(LocalDate.of(2026, 12, 25));
    }
}
