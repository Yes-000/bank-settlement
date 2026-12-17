package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.OutboxEventRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 아웃박스 상태 전이를 짧은 트랜잭션으로 분리한다.
 * 발송 자체(외부 호출)는 트랜잭션 밖에서 하고, 선점/완료/실패 기록만 여기서 한다.
 * 선점은 PENDING인 행만 SENDING으로 바꾸는 조건부 UPDATE라,
 * 워커가 여럿이어도 한 이벤트는 한 워커만 집어간다.
 */
@Component
public class OutboxClaimer {
    private final OutboxEventRepository events;
    public OutboxClaimer(OutboxEventRepository events) { this.events = events; }

    @Transactional(readOnly = true)
    public List<Long> pendingIds(int limit) {
        return events.findByStatusOrderByIdAsc(OutboxStatus.PENDING,
                org.springframework.data.domain.PageRequest.of(0, limit)).stream()
                .map(OutboxEvent::getId).toList();
    }

    /** 선점에 성공하면 이벤트를, 다른 워커가 먼저 집어갔으면 empty를 돌려준다. */
    @Transactional
    public Optional<OutboxEvent> claim(Long eventId) {
        int updated = events.claim(eventId, OutboxStatus.SENDING, OutboxStatus.PENDING);
        return updated == 1 ? events.findById(eventId) : Optional.empty();
    }

    @Transactional
    public void markSent(Long eventId, Instant sentAt) {
        events.findById(eventId).ifPresent(event -> event.markSent(sentAt));
    }

    /** 발송 실패 기록. 한도 전이면 PENDING으로 돌아가 다음 주기에 재시도된다. */
    @Transactional
    public void recordFailure(Long eventId, String error, int maxAttempts) {
        events.findById(eventId).ifPresent(event -> event.recordFailure(error, maxAttempts));
    }
}
