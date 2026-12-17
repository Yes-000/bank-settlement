package com.banksettlement.config;
import org.springframework.boot.context.properties.ConfigurationProperties;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;

/**
 * 정산 운영 설정. 공휴일 같은 매년 바뀌는 데이터와 튜닝 값은 코드가 아니라
 * application.yml에서 관리한다.
 */
@ConfigurationProperties("settlement")
public record SettlementProperties(Recovery recovery, Execution execution, Calendar calendar) {
    public SettlementProperties {
        if (recovery == null) recovery = new Recovery(null, null, null);
        if (execution == null) execution = new Execution(null, null, null, null);
        if (calendar == null) calendar = new Calendar(null);
    }

    /**
     * RUNNING 복구 설정.
     * heartbeatTimeout: 하트비트가 이 시간보다 오래 끊긴 RUNNING 배치는 실행 주체가 죽은 것으로 본다.
     * schedulerEnabled: 주기 스캔으로 죽은 배치를 자동 재개할지 여부.
     * schedulerDelay: 스캔 주기.
     */
    public record Recovery(Duration heartbeatTimeout, Boolean schedulerEnabled, Duration schedulerDelay) {
        public Recovery {
            if (heartbeatTimeout == null) heartbeatTimeout = Duration.ofMinutes(5);
            if (schedulerEnabled == null) schedulerEnabled = true;
            if (schedulerDelay == null) schedulerDelay = Duration.ofSeconds(60);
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
            if (parallelism == null || parallelism < 1) parallelism = 4;
            if (chunkSize == null || chunkSize < 1) chunkSize = 100;
            if (pageSize == null || pageSize < 1) pageSize = 5_000;
            if (heartbeatInterval == null) heartbeatInterval = Duration.ofSeconds(10);
        }
    }

    /** 영업일 캘린더 설정. holidays는 주말 외에 쉬는 날(공휴일·대체공휴일) 목록이다. */
    public record Calendar(List<LocalDate> holidays) {
        public Calendar {
            if (holidays == null) holidays = List.of();
        }
    }
}
