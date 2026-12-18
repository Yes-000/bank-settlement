package com.banksettlement.config;
import org.springframework.boot.context.properties.ConfigurationProperties;
import java.time.Duration;

/**
 * 실시간 이체(제품 레이어) 설정. 한도와 탐지 기준은 상품 정책이라
 * 코드가 아니라 application.yml에서 관리한다.
 *
 * 검증 정책: 값이 없으면 기본값, 명시적으로 잘못된 값(0 이하 등)은 기동 실패.
 * 예전에는 한도를 0으로 막으려 해도 조용히 기본 한도로 되돌아갔다(ECC 감사 사소 지적).
 * 이체를 전면 차단하려면 한도를 0이 아니라 최소 금액 미만(예: 1원 미만 불가라 사실상 차단)으로
 * 두거나 API 자체를 닫아야 한다(ADMIN_TOKEN 제거/demo 프로필).
 */
@ConfigurationProperties("transfer")
public record TransferProperties(Limits limits, Risk risk, Outbox outbox) {
    public TransferProperties {
        if (limits == null) limits = new Limits(null, null);
        if (risk == null) risk = new Risk(null, null, null);
        if (outbox == null) outbox = new Outbox(null, null, null);
        if (limits.daily() < limits.perTransaction())
            throw new IllegalArgumentException("transfer.limits.daily(" + limits.daily()
                    + ")는 per-transaction(" + limits.perTransaction() + ")보다 작을 수 없습니다.");
    }

    private static long positive(Long value, long fallback, String name) {
        if (value == null) return fallback;
        if (value < 1)
            throw new IllegalArgumentException(name + "는 1 이상이어야 합니다: " + value
                    + " (0으로 막는 설정은 지원하지 않습니다)");
        return value;
    }

    /** 이체 한도(원). 1회 한도와 1일(달력 날짜, Asia/Seoul) 누적 한도. */
    public record Limits(Long perTransaction, Long daily) {
        public Limits {
            perTransaction = positive(perTransaction, 5_000_000L, "transfer.limits.per-transaction");
            daily = positive(daily, 10_000_000L, "transfer.limits.daily");
        }
    }

    /**
     * 이상거래 플래그 기준.
     * highAmountThreshold: 이 금액 이상이면 고액 플래그.
     * rapidWindow/rapidCountThreshold: 이 시간 안에 보내는 계좌의 이체가 이 건수 이상이면 반복 플래그.
     */
    public record Risk(Long highAmountThreshold, Duration rapidWindow, Integer rapidCountThreshold) {
        public Risk {
            highAmountThreshold = positive(highAmountThreshold, 3_000_000L,
                    "transfer.risk.high-amount-threshold");
            if (rapidWindow == null) rapidWindow = Duration.ofMinutes(10);
            if (rapidWindow.isZero() || rapidWindow.isNegative())
                throw new IllegalArgumentException("transfer.risk.rapid-window는 양수여야 합니다: " + rapidWindow);
            if (rapidCountThreshold == null) rapidCountThreshold = 5;
            if (rapidCountThreshold < 2)
                throw new IllegalArgumentException("transfer.risk.rapid-count-threshold는 2 이상이어야 합니다: "
                        + rapidCountThreshold);
        }
    }

    /**
     * 아웃박스 발송 워커 설정.
     * maxAttempts: 이 횟수까지 실패하면 FAILED로 보존한다.
     * schedulerEnabled/schedulerDelay: 주기 발송 스케줄러 on/off와 주기.
     */
    public record Outbox(Integer maxAttempts, Boolean schedulerEnabled, Duration schedulerDelay) {
        public Outbox {
            if (maxAttempts == null) maxAttempts = 5;
            if (maxAttempts < 1 || maxAttempts > 100)
                throw new IllegalArgumentException("transfer.outbox.max-attempts는 1~100 범위여야 합니다: " + maxAttempts);
            if (schedulerEnabled == null) schedulerEnabled = true;
            if (schedulerDelay == null) schedulerDelay = Duration.ofSeconds(10);
            if (schedulerDelay.isZero() || schedulerDelay.isNegative())
                throw new IllegalArgumentException("transfer.outbox.scheduler-delay는 양수여야 합니다: " + schedulerDelay);
        }
    }
}
