package com.banksettlement.application;
import com.banksettlement.domain.OutboxEvent;

/**
 * 알림 발송 채널 추상화. 실제 푸시/SMS 연동은 이 인터페이스 뒤에 붙는다.
 * 전달 보장은 at-least-once이므로, 수신 쪽은 payload의 eventId로 중복을 걸러야 한다.
 */
public interface NotificationSender {
    void send(OutboxEvent event);
}
