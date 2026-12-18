package com.banksettlement.infrastructure;
import com.banksettlement.domain.*;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.time.Instant;
import java.util.*;
public interface SettlementBatchRepository extends JpaRepository<SettlementBatch, Long> {
    Optional<SettlementBatch> findBySettlementKey(String settlementKey);
    Optional<SettlementBatch> findTopByOrderByIdDesc();
    @Lock(LockModeType.PESSIMISTIC_WRITE) @Query("select b from SettlementBatch b where b.id = :id")
    Optional<SettlementBatch> findByIdForUpdate(@Param("id") Long id);
    long countByStatus(SettlementStatus status);
    /** 하트비트가 기준 시각보다 오래 끊긴 RUNNING 배치(죽은 실행 후보). */
    @Query("select b from SettlementBatch b where b.status = :status and b.heartbeatAt is not null "
            + "and b.heartbeatAt < :threshold order by b.id asc")
    List<SettlementBatch> findStaleRunning(@Param("status") SettlementStatus status,
                                           @Param("threshold") Instant threshold);
    @Query("select coalesce(sum(b.recoveryCount), 0) from SettlementBatch b")
    long sumRecoveryCount();

    /**
     * 하트비트 갱신은 실행 소유자만 할 수 있다(fencing).
     * stale 판정된 옛 실행의 heartbeat가 새 실행의 사망을 가리지 못하게,
     * RUNNING + 실행 토큰 일치를 조건으로 건 조건부 UPDATE로 갱신한다.
     * 갱신 건수 0이면 소유권을 잃은 것이다.
     */
    @Modifying
    @Query("update SettlementBatch b set b.heartbeatAt = :now "
            + "where b.id = :id and b.status = :running and b.executionToken = :token")
    int touchHeartbeatIfOwner(@Param("id") Long id, @Param("token") String token,
                              @Param("now") Instant now,
                              @Param("running") SettlementStatus running);
}
