package com.banksettlement.application;
import com.banksettlement.domain.OutboxEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 기본 발송 채널: 로그로 남긴다. 실제 채널 연동 전까지의 자리 표시자다.
 * payload에는 계좌번호·금액이 들어 있어 원문을 로그에 남기지 않는다(ECC 감사 중요7).
 * 추적에 필요한 이벤트 식별자만 남기고 payload는 길이만 기록한다.
 */
@Component
public class LoggingNotificationSender implements NotificationSender {
    private static final Logger log = LoggerFactory.getLogger(LoggingNotificationSender.class);

    @Override
    public void send(OutboxEvent event) {
        log.info("알림 발송 eventId={} type={} aggregate={}:{} payload=***({}자)",
                event.getId(), event.getEventType(),
                event.getAggregateType(), event.getAggregateId(),
                event.getPayload() == null ? 0 : event.getPayload().length());
    }
}
