package com.banksettlement.infrastructure;
import com.banksettlement.domain.*;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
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

    /** 대사 집계: entry를 엔티티로 올리지 않고 계좌별 순액/누적 delta만 읽는다(N+1 방지). */
    @Query("select e.account.id as accountId, e.account.accountNumber as accountNumber, "
            + "e.netAmount as netAmount, e.appliedDelta as appliedDelta, "
            + "e.transactionCount as transactionCount "
            + "from SettlementEntry e where e.batch.id = :batchId order by e.account.id asc")
    List<EntryNetView> findNetByBatchId(@Param("batchId") Long batchId);

    /** 대사 집계: 역분개 순액 합계. 원본 entry 합계와 반대여야 한다. */
    @Query("select coalesce(sum(r.netAmount), 0) from ReversalEntry r where r.batch.id = :batchId")
    long sumReversalNetAmountByBatchId(@Param("batchId") Long batchId);

    interface EntryNetView {
        Long getAccountId();
        String getAccountNumber();
        long getNetAmount();
        long getAppliedDelta();
        int getTransactionCount();
    }
}
