package com.banksettlement.domain;
import jakarta.persistence.*;
import java.time.Instant;

/**
 * 알림 아웃박스 이벤트.
 *
 * 이체와 같은 DB 트랜잭션에 기록되므로, 이체가 커밋됐으면 이벤트도 반드시 존재한다.
 * 발송은 별도 워커가 PENDING을 선점(SENDING 전이)해서 수행한다.
 * 선점에 성공한 워커만 보내므로 워커가 여럿이어도 같은 이벤트를 동시에 보내지 않는다.
 * 다만 "보낸 직후 SENT 기록 전에 워커가 죽는" 경우 재발송될 수 있어 전달 보장은
 * at-least-once다. payload에 eventId를 넣어 수신 쪽이 중복을 걸러낼 수 있게 한다.
 */
@Entity @Table(name = "outbox_events",
    uniqueConstraints = @UniqueConstraint(name = "uq_outbox_aggregate_event",
            columnNames = {"aggregate_type", "aggregate_id", "event_type"}),
    indexes = @Index(name = "idx_outbox_status_id", columnList = "status,id"))
public class OutboxEvent {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(name = "event_type", nullable = false, length = 50) private String eventType;
    @Column(name = "aggregate_type", nullable = false, length = 50) private String aggregateType;
    @Column(name = "aggregate_id", nullable = false) private Long aggregateId;
    @Column(nullable = false, length = 2000) private String payload;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20)
    private OutboxStatus status = OutboxStatus.PENDING;
    @Column(name = "attempt_count", nullable = false) private int attemptCount;
    @Column(name = "last_error", length = 500) private String lastError;
    @Column(nullable = false) private Instant createdAt;
    @Column(name = "sent_at") private Instant sentAt;
    protected OutboxEvent() {}
    public OutboxEvent(String eventType, String aggregateType, Long aggregateId, String payload, Instant createdAt) {
        this.eventType = eventType; this.aggregateType = aggregateType; this.aggregateId = aggregateId;
        this.payload = payload; this.createdAt = createdAt;
    }
    public void markSent(Instant sentAt) { this.status = OutboxStatus.SENT; this.sentAt = sentAt; }
    /** 발송 실패 기록. 한도에 닿으면 FAILED로 보존하고, 아니면 PENDING으로 돌려 재시도 대상이 된다. */
    public void recordFailure(String error, int maxAttempts) {
        this.attemptCount++;
        this.lastError = error != null && error.length() > 500 ? error.substring(0, 500) : error;
        this.status = attemptCount >= maxAttempts ? OutboxStatus.FAILED : OutboxStatus.PENDING;
    }
    public Long getId() { return id; }
    public String getEventType() { return eventType; }
    public String getAggregateType() { return aggregateType; }
    public Long getAggregateId() { return aggregateId; }
    public String getPayload() { return payload; }
    public OutboxStatus getStatus() { return status; }
    public int getAttemptCount() { return attemptCount; }
    public String getLastError() { return lastError; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getSentAt() { return sentAt; }
}
