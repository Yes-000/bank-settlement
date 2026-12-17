package com.banksettlement.infrastructure;
import com.banksettlement.domain.*;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.time.LocalDate;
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
                                           @Param("threshold") java.time.Instant threshold);
    @Query("select coalesce(sum(b.recoveryCount), 0) from SettlementBatch b")
    long sumRecoveryCount();
}
