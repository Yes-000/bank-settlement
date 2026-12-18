package com.banksettlement.domain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 영업일 판정.
 *
 * 은행 정산은 영업일 단위로 돈다. 주말이나 공휴일에 들어온 거래는
 * 그날 정산하지 않고 다음 영업일로 이월한다(roll-forward).
 * 공휴일 목록은 코드에 박지 않고 설정(settlement.calendar.holidays)에서 받는다.
 * 매년 바뀌는 데이터이기 때문이다.
 *
 * 만료 처리(ECC 감사 사소 지적): 공휴일 데이터가 없는 연도를 판정하면 조용히 틀리는 대신
 * 연도당 한 번 경고 로그를 남긴다. 예외로 정산 자체를 막지는 않는다(주말 판정은 계속 유효하고,
 * 공휴일 누락은 운영자가 설정을 갱신해 고칠 문제이지 거래를 멈출 문제는 아니기 때문).
 * 기동 시점 경고는 AppConfig가 담당한다.
 */
public class BusinessCalendar {
    private static final Logger log = LoggerFactory.getLogger(BusinessCalendar.class);

    private final Set<LocalDate> holidays;
    private final int maxHolidayYear;
    private final AtomicInteger lastWarnedYear = new AtomicInteger(Integer.MIN_VALUE);

    public BusinessCalendar(Set<LocalDate> holidays) {
        this.holidays = holidays == null ? Set.of() : Set.copyOf(holidays);
        this.maxHolidayYear = this.holidays.stream().mapToInt(LocalDate::getYear).max().orElse(0);
    }

    public boolean isBusinessDay(LocalDate date) {
        warnIfBeyondCoverage(date.getYear());
        DayOfWeek day = date.getDayOfWeek();
        return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY && !holidays.contains(date);
    }

    /** 영업일이면 그대로, 아니면 다음 영업일로 이월한 날짜를 돌려준다. */
    public LocalDate rollForward(LocalDate date) {
        LocalDate result = date;
        // 공휴일 목록이 비정상적으로 길어도 무한 루프에 빠지지 않게 상한을 둔다
        for (int i = 0; i < 370; i++) {
            if (isBusinessDay(result)) return result;
            result = result.plusDays(1);
        }
        throw new IllegalStateException("370일 안에 영업일이 없습니다. 공휴일 설정을 확인하세요: " + date);
    }

    /** 주어진 날짜 다음의 첫 영업일. */
    public LocalDate nextBusinessDay(LocalDate date) {
        return rollForward(date.plusDays(1));
    }

    public Set<LocalDate> holidays() { return holidays; }

    /** 공휴일 데이터가 커버하는 마지막 연도. 데이터가 없으면 0. */
    public int maxHolidayYear() { return maxHolidayYear; }

    private void warnIfBeyondCoverage(int year) {
        if (year > maxHolidayYear && lastWarnedYear.getAndSet(year) != year)
            log.warn("공휴일 데이터가 {}년까지만 있어 {}년 영업일 판정은 주말만 반영합니다. "
                    + "settlement.calendar.holidays를 갱신하세요.", maxHolidayYear, year);
    }
}
