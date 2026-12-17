package com.banksettlement.infrastructure;
import com.banksettlement.domain.*;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.time.LocalDate;
import java.util.*;
public interface SettlementEntryRepository extends JpaRepository<SettlementEntry, Long> {
    Optional<SettlementEntry> findByBatchIdAndAccountId(Long batchId, Long accountId);
    @Query("select e from SettlementEntry e where e.batch.id = :batchId and e.account.id in :accountIds")
    List<SettlementEntry> findByBatchIdAndAccountIdIn(@Param("batchId") Long batchId,
                                                      @Param("accountIds") List<Long> accountIds);
    @Query("select e from SettlementEntry e join fetch e.account where e.batch.id = :batchId order by e.account.id asc")
    List<SettlementEntry> findByBatchIdOrderByAccountIdAsc(@Param("batchId") Long batchId);
    @Query("select e from SettlementEntry e join fetch e.account "
            + "where e.batch.id = :batchId and e.status = :status order by e.account.id asc")
    List<SettlementEntry> findByBatchIdAndStatus(@Param("batchId") Long batchId,
                                                 @Param("status") EntryStatus status);
    long countByStatus(EntryStatus status);
}
