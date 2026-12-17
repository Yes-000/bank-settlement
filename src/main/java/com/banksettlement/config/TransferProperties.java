package com.banksettlement.config;
import org.springframework.boot.context.properties.ConfigurationProperties;
import java.time.Duration;

/**
 * 실시간 이체(제품 레이어) 설정. 한도와 탐지 기준은 상품 정책이라
 * 코드가 아니라 application.yml에서 관리한다.
 */
@ConfigurationProperties("transfer")
public record TransferProperties(Limits limits, Risk risk, Outbox outbox) {
    public TransferProperties {
        if (limits == null) limits = new Limits(null, null);
        if (risk == null) risk = new Risk(null, null, null);
        if (outbox == null) outbox = new Outbox(null, null, null);
    }

    /** 이체 한도(원). 1회 한도와 1일(달력 날짜, Asia/Seoul) 누적 한도. */
    public record Limits(Long perTransaction, Long daily) {
        public Limits {
            if (perTransaction == null || perTransaction < 1) perTransaction = 5_000_000L;
            if (daily == null || daily < 1) daily = 10_000_000L;
        }
    }

    /**
     * 이상거래 플래그 기준.
     * highAmountThreshold: 이 금액 이상이면 고액 플래그.
     * rapidWindow/rapidCountThreshold: 이 시간 안에 보내는 계좌의 이체가 이 건수 이상이면 반복 플래그.
     */
    public record Risk(Long highAmountThreshold, Duration rapidWindow, Integer rapidCountThreshold) {
        public Risk {
            if (highAmountThreshold == null || highAmountThreshold < 1) highAmountThreshold = 3_000_000L;
            if (rapidWindow == null) rapidWindow = Duration.ofMinutes(10);
            if (rapidCountThreshold == null || rapidCountThreshold < 2) rapidCountThreshold = 5;
        }
    }

    /**
     * 아웃박스 발송 워커 설정.
     * maxAttempts: 이 횟수까지 실패하면 FAILED로 보존한다.
     * schedulerEnabled/schedulerDelay: 주기 발송 스케줄러 on/off와 주기.
     */
    public record Outbox(Integer maxAttempts, Boolean schedulerEnabled, Duration schedulerDelay) {
        public Outbox {
            if (maxAttempts == null || maxAttempts < 1) maxAttempts = 5;
            if (schedulerEnabled == null) schedulerEnabled = true;
            if (schedulerDelay == null) schedulerDelay = Duration.ofSeconds(10);
        }
    }
}
