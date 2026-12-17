package com.banksettlement.infrastructure;
import com.banksettlement.domain.*;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.util.*;
public interface OutboxEventRepository extends JpaRepository<OutboxEvent, Long> {
    Optional<OutboxEvent> findByAggregateTypeAndAggregateIdAndEventType(
            String aggregateType, Long aggregateId, String eventType);
    List<OutboxEvent> findByStatusOrderByIdAsc(OutboxStatus status,
                                                org.springframework.data.domain.Pageable pageable);
    List<OutboxEvent> findAllByOrderByIdDesc(org.springframework.data.domain.Pageable pageable);
    long countByStatus(OutboxStatus status);

    /**
     * 발송 선점: PENDING인 이벤트만 SENDING으로 전이시킨다.
     * 갱신 건수가 1인 워커만 발송 자격을 얻으므로, 워커가 여럿이어도 중복 발송이 없다.
     */
    @Modifying
    @Query("update OutboxEvent e set e.status = :sending where e.id = :id and e.status = :pending")
    int claim(@Param("id") Long id, @Param("sending") OutboxStatus sending,
              @Param("pending") OutboxStatus pending);
}
