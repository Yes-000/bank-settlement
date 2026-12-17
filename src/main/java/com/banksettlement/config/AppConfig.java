package com.banksettlement.config;
import com.banksettlement.domain.BusinessCalendar;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import java.time.Clock;
import java.util.HashSet;

@Configuration
@EnableScheduling
@EnableConfigurationProperties({SettlementProperties.class, TransferProperties.class})
public class AppConfig {
    /** 하트비트/복구 판정 같은 시간 의존 로직을 테스트에서 고정할 수 있게 Clock을 주입받는다. */
    @Bean
    public Clock clock() { return Clock.systemUTC(); }

    @Bean
    public BusinessCalendar businessCalendar(SettlementProperties properties) {
        return new BusinessCalendar(new HashSet<>(properties.calendar().holidays()));
    }
}
