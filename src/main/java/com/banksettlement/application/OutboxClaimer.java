package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.OutboxEventRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 아웃박스 상태 전이를 짧은 트랜잭션으로 분리한다.
 * 발송 자체(외부 호출)는 트랜잭션 밖에서 하고, 선점/완료/실패 기록만 여기서 한다.
 * 선점은 PENDING인 행만 SENDING으로 바꾸는 조건부 UPDATE라,
 * 워커가 여럿이어도 한 이벤트는 한 워커만 집어간다.
 *
 * 선점에는 lease(claimed_at + claim_token)를 남긴다(ECC 감사 중요1).
 * 선점한 워커가 완료/실패 기록 전에 죽으면 lease 만료 뒤 다른 워커가 회수해
 * 다시 발송하므로 SENDING 고착으로 알림이 조용히 유실되지 않는다.
 * 완료/실패 전이는 토큰이 일치할 때만 반영돼, lease를 잃은 옛 워커가
 * 새 워커의 상태를 덮어쓰지 못한다. 단, 발송 자체가 lease보다 오래 걸리면
 * 같은 이벤트가 두 번 발송될 수 있다(at-least-once, payload eventId로 중복 제거).
 */
@Component
public class OutboxClaimer {
    /** 선점 lease. 이 시간 안에 완료/실패가 기록되지 않으면 죽은 워커로 보고 회수한다. */
    public static final Duration CLAIM_LEASE = Duration.ofMinutes(5);

    private final OutboxEventRepository events;
    private final Clock clock;
    public OutboxClaimer(OutboxEventRepository events, Clock clock) {
        this.events = events; this.clock = clock;
    }

    /** 발송 후보 id: PENDING + lease 만료된 SENDING(고착 회수 대상). 오래된 순이다. */
    @Transactional(readOnly = true)
    public List<Long> pendingIds(int limit) {
        Instant leaseExpiredBefore = clock.instant().minus(CLAIM_LEASE);
        return events.findClaimableIds(OutboxStatus.PENDING, OutboxStatus.SENDING,
                leaseExpiredBefore, PageRequest.of(0, limit));
    }

    /**
     * 선점에 성공하면 이벤트를, 다른 워커가 먼저 집어갔으면 empty를 돌려준다.
     * 반환된 이벤트의 claimToken이 이번 선점의 토큰이며, 완료/실패 기록에 그대로 넘긴다.
     */
    @Transactional
    public Optional<OutboxEvent> claim(Long eventId) {
        Instant now = clock.instant();
        String claimToken = UUID.randomUUID().toString();
        int updated = events.claim(eventId, claimToken, now, now.minus(CLAIM_LEASE),
                OutboxStatus.SENDING, OutboxStatus.PENDING);
        return updated == 1 ? events.findById(eventId) : Optional.empty();
    }

    /** 발송 완료 기록. 토큰이 일치해 실제로 전이됐으면 true, lease를 잃었으면 false. */
    @Transactional
    public boolean markSent(Long eventId, String claimToken, Instant sentAt) {
        return events.markSentIfClaimed(eventId, claimToken, sentAt,
                OutboxStatus.SENT, OutboxStatus.SENDING) == 1;
    }

    /**
     * 발송 실패 기록. 한도 전이면 PENDING으로 돌아가 다음 주기에 재시도된다.
     * 토큰이 일치해 실제로 전이됐으면 true, lease를 잃었으면 false.
     */
    @Transactional
    public boolean recordFailure(Long eventId, String claimToken, String error, int maxAttempts) {
        String truncated = error != null && error.length() > 500 ? error.substring(0, 500) : error;
        return events.recordFailureIfClaimed(eventId, claimToken, truncated, maxAttempts,
                OutboxStatus.FAILED, OutboxStatus.PENDING, OutboxStatus.SENDING) == 1;
    }
}
