package com.banksettlement.domain;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Set;

/**
 * 영업일 판정.
 *
 * 은행 정산은 영업일 단위로 돈다. 주말이나 공휴일에 들어온 거래는
 * 그날 정산하지 않고 다음 영업일로 이월한다(roll-forward).
 * 공휴일 목록은 코드에 박지 않고 설정(settlement.calendar.holidays)에서 받는다.
 * 매년 바뀌는 데이터이기 때문이다.
 */
public class BusinessCalendar {
    private final Set<LocalDate> holidays;

    public BusinessCalendar(Set<LocalDate> holidays) {
        this.holidays = holidays == null ? Set.of() : Set.copyOf(holidays);
    }

    public boolean isBusinessDay(LocalDate date) {
        DayOfWeek day = date.getDayOfWeek();
        return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY && !holidays.contains(date);
    }

    /** 영업일이면 그대로, 아니면 다음 영업일로 이월한 날짜를 돌려준다. */
    public LocalDate rollForward(LocalDate date) {
        LocalDate result = date;
        while (!isBusinessDay(result)) result = result.plusDays(1);
        return result;
    }

    /** 주어진 날짜 다음의 첫 영업일. */
    public LocalDate nextBusinessDay(LocalDate date) {
        return rollForward(date.plusDays(1));
    }

    public Set<LocalDate> holidays() { return holidays; }
}
