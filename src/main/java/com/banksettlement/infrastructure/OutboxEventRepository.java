package com.banksettlement.infrastructure;
import com.banksettlement.domain.*;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.time.Instant;
import java.util.*;
public interface OutboxEventRepository extends JpaRepository<OutboxEvent, Long> {
    Optional<OutboxEvent> findByAggregateTypeAndAggregateIdAndEventType(
            String aggregateType, Long aggregateId, String eventType);
    List<OutboxEvent> findByStatusOrderByIdAsc(OutboxStatus status, Pageable pageable);
    List<OutboxEvent> findAllByOrderByIdDesc(Pageable pageable);
    long countByStatus(OutboxStatus status);

    /**
     * 발송 후보: PENDING이거나, lease가 만료된 SENDING(선점한 워커가 죽은 것으로 본다).
     * claimed_at이 null인 SENDING은 lease 도입 전 행이라 즉시 회수 대상이다.
     */
    @Query("select e.id from OutboxEvent e "
            + "where e.status = :pending "
            + "or (e.status = :sending and (e.claimedAt is null or e.claimedAt < :leaseExpiredBefore)) "
            + "order by e.id asc")
    List<Long> findClaimableIds(@Param("pending") OutboxStatus pending,
                                @Param("sending") OutboxStatus sending,
                                @Param("leaseExpiredBefore") Instant leaseExpiredBefore,
                                Pageable pageable);

    /**
     * 발송 선점: PENDING이거나 lease가 만료된 SENDING만 새 토큰으로 SENDING 전이시킨다.
     * 갱신 건수가 1인 워커만 발송 자격을 얻으므로, 워커가 여럿이어도 중복 발송이 없고
     * 죽은 워커가 남긴 SENDING 고착도 lease 만료 뒤 회수된다(ECC 감사 중요1).
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update OutboxEvent e set e.status = :sending, e.claimedAt = :claimedAt, "
            + "e.claimToken = :claimToken "
            + "where e.id = :id and (e.status = :pending "
            + "or (e.status = :sending and (e.claimedAt is null or e.claimedAt < :leaseExpiredBefore)))")
    int claim(@Param("id") Long id, @Param("claimToken") String claimToken,
              @Param("claimedAt") Instant claimedAt,
              @Param("leaseExpiredBefore") Instant leaseExpiredBefore,
              @Param("sending") OutboxStatus sending, @Param("pending") OutboxStatus pending);

    /**
     * 발송 완료 전이. 선점 토큰이 일치할 때만 SENT가 된다.
     * lease를 잃은 옛 워커의 늦은 완료 기록은 갱신 0건으로 무시된다(fencing).
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update OutboxEvent e set e.status = :sent, e.sentAt = :sentAt, "
            + "e.claimedAt = null, e.claimToken = null "
            + "where e.id = :id and e.status = :sending and e.claimToken = :claimToken")
    int markSentIfClaimed(@Param("id") Long id, @Param("claimToken") String claimToken,
                          @Param("sentAt") Instant sentAt,
                          @Param("sent") OutboxStatus sent, @Param("sending") OutboxStatus sending);

    /**
     * 발송 실패 전이. 선점 토큰이 일치할 때만 시도 횟수를 올리고,
     * 한도에 닿으면 FAILED로 보존, 아니면 PENDING으로 돌려 재시도 대상이 된다.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update OutboxEvent e set e.attemptCount = e.attemptCount + 1, e.lastError = :error, "
            + "e.status = case when e.attemptCount + 1 >= :maxAttempts then :failed else :pending end, "
            + "e.claimedAt = null, e.claimToken = null "
            + "where e.id = :id and e.status = :sending and e.claimToken = :claimToken")
    int recordFailureIfClaimed(@Param("id") Long id, @Param("claimToken") String claimToken,
                               @Param("error") String error, @Param("maxAttempts") int maxAttempts,
                               @Param("failed") OutboxStatus failed,
                               @Param("pending") OutboxStatus pending,
                               @Param("sending") OutboxStatus sending);
}
