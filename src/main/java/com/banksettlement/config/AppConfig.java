package com.banksettlement.config;
import com.banksettlement.domain.BusinessCalendar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import java.time.Clock;
import java.time.LocalDate;
import java.util.HashSet;

@Configuration
@EnableScheduling
@EnableConfigurationProperties({SettlementProperties.class, TransferProperties.class})
public class AppConfig {
    private static final Logger log = LoggerFactory.getLogger(AppConfig.class);

    /** 하트비트/복구 판정 같은 시간 의존 로직을 테스트에서 고정할 수 있게 Clock을 주입받는다. */
    @Bean
    public Clock clock() { return Clock.systemUTC(); }

    @Bean
    public BusinessCalendar businessCalendar(SettlementProperties properties) {
        BusinessCalendar calendar = new BusinessCalendar(new HashSet<>(properties.calendar().holidays()));
        // 공휴일 데이터가 올해+1년까지 없으면 기동 시점에 크게 경고한다(조용히 틀리는 것 방지).
        int coveredUntil = calendar.maxHolidayYear();
        int neededUntil = LocalDate.now().getYear() + 1;
        if (coveredUntil < neededUntil)
            log.warn("공휴일 데이터가 {}년까지만 있습니다. {}년 공휴일을 settlement.calendar.holidays에 "
                    + "추가하세요. 그전까지 해당 연도 영업일 판정은 주말만 반영합니다.", coveredUntil, neededUntil);
        return calendar;
    }

    /**
     * 스케줄러 스레드 풀. 기본 단일 스레드면 복구 스캔(긴 정산 재개 가능)이
     * 아웃박스 릴레이를 굶길 수 있어 풀을 나눠 쓴다(감사 사소 지적).
     * 복구 스캔과 아웃박스 릴레이는 전용 풀을 따로 써서 서로를 굶기지 않는다.
     */
    @Bean
    public TaskScheduler taskScheduler() { return scheduler("bank-scheduler-", 2); }

    @Bean
    public TaskScheduler recoveryScheduler() { return scheduler("bank-recovery-", 1); }

    @Bean
    public TaskScheduler outboxScheduler() { return scheduler("bank-outbox-", 2); }

    private TaskScheduler scheduler(String prefix, int poolSize) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(poolSize);
        scheduler.setThreadNamePrefix(prefix);
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(30);
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }
}
