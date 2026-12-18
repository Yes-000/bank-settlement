package com.banksettlement.config;
import org.springframework.boot.context.properties.ConfigurationProperties;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;

/**
 * 정산 운영 설정. 공휴일 같은 매년 바뀌는 데이터와 튜닝 값은 코드가 아니라
 * application.yml에서 관리한다.
 *
 * 검증 정책(ECC 감사 사소 지적): 값이 아예 없으면 기본값을 쓰지만,
 * 명시적으로 잘못된 값(0 이하 등)은 조용히 기본값으로 되돌리지 않고 기동을 실패시킨다.
 * 운영자가 의도한 설정이 무시된 채 도는 것이 더 위험하기 때문이다.
 */
@ConfigurationProperties("settlement")
public record SettlementProperties(Recovery recovery, Execution execution, Calendar calendar) {
    public SettlementProperties {
        if (recovery == null) recovery = new Recovery(null, null, null);
        if (execution == null) execution = new Execution(null, null, null, null);
        if (calendar == null) calendar = new Calendar(null);
    }

    static Duration positive(Duration value, Duration fallback, String name) {
        if (value == null) return fallback;
        if (value.isZero() || value.isNegative())
            throw new IllegalArgumentException(name + "는 양수여야 합니다: " + value);
        return value;
    }

    static int inRange(Integer value, int fallback, int min, int max, String name) {
        if (value == null) return fallback;
        if (value < min || value > max)
            throw new IllegalArgumentException(name + "는 " + min + "~" + max + " 범위여야 합니다: " + value);
        return value;
    }

    /**
     * RUNNING 복구 설정.
     * heartbeatTimeout: 하트비트가 이 시간보다 오래 끊긴 RUNNING 배치는 실행 주체가 죽은 것으로 본다.
     * schedulerEnabled: 주기 스캔으로 죽은 배치를 자동 재개할지 여부.
     * schedulerDelay: 스캔 주기.
     */
    public record Recovery(Duration heartbeatTimeout, Boolean schedulerEnabled, Duration schedulerDelay) {
        public Recovery {
            heartbeatTimeout = positive(heartbeatTimeout, Duration.ofMinutes(5),
                    "settlement.recovery.heartbeat-timeout");
            if (schedulerEnabled == null) schedulerEnabled = true;
            schedulerDelay = positive(schedulerDelay, Duration.ofSeconds(60),
                    "settlement.recovery.scheduler-delay");
        }
    }

    /**
     * 실행 튜닝.
     * parallelism: 단독 거래 청크를 동시에 처리할 스레드 수(1이면 순차).
     * chunkSize: 청크 하나에 묶는 계좌 수. 클수록 커밋이 줄지만 DB 오류 시 롤백 범위가 커진다.
     * pageSize: PENDING 거래를 커서로 읽어올 페이지 크기(거래 건수).
     * heartbeatInterval: 실행 중 하트비트를 갱신하는 최소 간격.
     */
    public record Execution(Integer parallelism, Integer chunkSize, Integer pageSize, Duration heartbeatInterval) {
        public Execution {
            parallelism = inRange(parallelism, 4, 1, 64, "settlement.execution.parallelism");
            chunkSize = inRange(chunkSize, 100, 1, 10_000, "settlement.execution.chunk-size");
            pageSize = inRange(pageSize, 5_000, 1, 50_000, "settlement.execution.page-size");
            heartbeatInterval = positive(heartbeatInterval, Duration.ofSeconds(10),
                    "settlement.execution.heartbeat-interval");
        }
    }

    /** 영업일 캘린더 설정. holidays는 주말 외에 쉬는 날(공휴일·대체공휴일) 목록이다. */
    public record Calendar(List<LocalDate> holidays) {
        public Calendar {
            if (holidays == null) holidays = List.of();
            if (holidays.stream().anyMatch(h -> h == null))
                throw new IllegalArgumentException("settlement.calendar.holidays에 빈 날짜가 있습니다.");
            holidays = List.copyOf(holidays);
        }
    }
}
