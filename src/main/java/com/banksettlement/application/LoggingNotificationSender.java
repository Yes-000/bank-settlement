package com.banksettlement.application;
import com.banksettlement.domain.OutboxEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** 기본 발송 채널: 로그로 남긴다. 실제 채널 연동 전까지의 자리 표시자다. */
@Component
public class LoggingNotificationSender implements NotificationSender {
    private static final Logger log = LoggerFactory.getLogger(LoggingNotificationSender.class);

    @Override
    public void send(OutboxEvent event) {
        log.info("알림 발송 eventId={} type={} payload={}",
                event.getId(), event.getEventType(), event.getPayload());
    }
}
