package com.banksettlement.application;
import com.banksettlement.config.TransferProperties;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.OutboxEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Clock;
import java.util.List;
import java.util.Optional;

/**
 * 아웃박스 발송 워커.
 *
 * 오래된 PENDING부터 선점해 보내고, 성공하면 SENT, 실패하면 시도 횟수를 남기고
 * PENDING으로 돌려 다음 주기에 재시도한다. 한도를 넘기면 FAILED로 보존된다(삭제 없음).
 * 선점(SENDING 전이)에 성공한 워커만 보내므로 중복 발송은 없고,
 * "보낸 직후 SENT 기록 전에 죽는" 경우에만 재발송될 수 있다(at-least-once).
 * 그 경우에도 payload의 eventId로 수신 쪽이 중복을 걸러낼 수 있다.
 *
 * 선점에는 lease(claimed_at + claim_token)가 붙는다(ECC 감사 중요1).
 * 선점 뒤 죽은 워커가 남긴 SENDING은 lease 만료 뒤 다른 워커가 회수해 재발송하고,
 * 완료/실패 기록은 토큰이 일치할 때만 반영된다.
 */
@Service
public class OutboxRelayService {
    private static final Logger log = LoggerFactory.getLogger(OutboxRelayService.class);

    private final OutboxClaimer claimer;
    private final OutboxEventRepository events;
    private final NotificationSender sender;
    private final TransferProperties properties;
    private final Clock clock;

    public OutboxRelayService(OutboxClaimer claimer, OutboxEventRepository events,
                              NotificationSender sender, TransferProperties properties, Clock clock) {
        this.claimer = claimer; this.events = events; this.sender = sender;
        this.properties = properties; this.clock = clock;
    }

    public record RelayResult(int claimed, int sent, int failed) {}

    /**
     * 발송 후보(PENDING + lease 만료된 SENDING)를 최대 limit건 발송한다.
     * 수동 호출(API)과 스케줄러가 같은 경로를 쓴다.
     */
    public RelayResult relayPending(int limit) {
        int claimed = 0, sent = 0, failed = 0;
        for (Long eventId : claimer.pendingIds(Math.min(Math.max(limit, 1), 500))) {
            Optional<OutboxEvent> maybeEvent = claimer.claim(eventId);
            if (maybeEvent.isEmpty()) continue; // 다른 워커가 먼저 집어감
            claimed++;
            OutboxEvent event = maybeEvent.get();
            String claimToken = event.getClaimToken();
            try {
                sender.send(event);
                if (claimer.markSent(eventId, claimToken, clock.instant())) {
                    sent++;
                } else {
                    // 발송이 lease보다 오래 걸려 다른 워커가 회수한 경우.
                    // 상태는 새 소유자가 기록하므로 여기서 덮어쓰지 않는다(중복 발송은 eventId로 제거).
                    log.warn("알림 발송 완료 기록 생략(선점 lease 만료) eventId={}", eventId);
                }
            } catch (RuntimeException e) {
                boolean recorded = claimer.recordFailure(eventId, claimToken,
                        String.valueOf(e.getMessage()), properties.outbox().maxAttempts());
                if (recorded) {
                    failed++;
                } else {
                    log.warn("알림 발송 실패 기록 생략(선점 lease 만료) eventId={}", eventId);
                }
                // 예외 메시지에 payload(계좌·금액)가 섞일 수 있어 로그에는 종류만 남긴다.
                log.warn("알림 발송 실패 eventId={} 시도={} 사유={}",
                        eventId, event.getAttemptCount() + 1, e.getClass().getSimpleName());
            }
        }
        return new RelayResult(claimed, sent, failed);
    }

    @Scheduled(scheduler = "outboxScheduler", fixedDelayString = "${transfer.outbox.scheduler-delay:10s}")
    public void relayScheduled() {
        if (!properties.outbox().schedulerEnabled()) return;
        relayPending(100);
    }

    /** 운영 조회: 최근 아웃박스 이벤트(상태 필터 선택). */
    @Transactional(readOnly = true)
    public List<OutboxEvent> recentEvents(OutboxStatus status, int size) {
        int pageSize = Math.min(Math.max(size, 1), 100);
        return status == null
                ? events.findAllByOrderByIdDesc(PageRequest.of(0, pageSize))
                : events.findByStatusOrderByIdAsc(status, PageRequest.of(0, pageSize));
    }
}
