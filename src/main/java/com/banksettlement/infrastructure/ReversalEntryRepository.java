package com.banksettlement.infrastructure;
import com.banksettlement.domain.*;
import org.springframework.data.jpa.repository.*;
import java.util.*;
public interface ReversalEntryRepository extends JpaRepository<ReversalEntry, Long> {
    @Query("select r from ReversalEntry r join fetch r.account join fetch r.originalEntry "
            + "where r.batch.id = :batchId order by r.account.id asc")
    List<ReversalEntry> findByBatchIdOrderByAccountIdAsc(@org.springframework.data.repository.query.Param("batchId") Long batchId);
    long countByBatchId(Long batchId);
}
