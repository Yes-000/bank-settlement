package com.banksettlement.infrastructure;
import com.banksettlement.domain.*;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.time.LocalDate;
import java.util.*;
public interface TransactionRepository extends JpaRepository<Transaction, Long> {
    Optional<Transaction> findByTransactionKey(String transactionKey);
    List<Transaction> findByBusinessDateAndStatusOrderByAccountIdAscIdAsc(LocalDate businessDate, TransactionStatus status);
    List<Transaction> findBySettlementBatchId(Long batchId);
    long countByTransactionKey(String transactionKey);
    long countByStatus(TransactionStatus status);
    /** 대사 검증용: 해당 영업일에 실시간으로 이미 반영된 거래(배치가 건너뛴 분). */
    List<Transaction> findByBusinessDateAndChannel(LocalDate businessDate, TransactionChannel channel);

    /**
     * 거래내역 커서 페이지네이션: id가 cursor보다 작은 거래를 최신순으로 읽는다.
     * (account_id, id) 인덱스를 타므로 내역이 쌓여도 페이지 비용이 일정하다.
     * offset 방식과 달리 조회 도중 새 거래가 들어와도 페이지가 밀리지 않는다.
     */
    @Query("select t from Transaction t left join fetch t.counterpartyAccount "
            + "where t.account.id = :accountId and (:cursor is null or t.id < :cursor) "
            + "order by t.id desc")
    List<Transaction> findHistory(@Param("accountId") Long accountId, @Param("cursor") Long cursor,
                                  org.springframework.data.domain.Pageable pageable);

    /** PENDING 거래를 엔티티 전체가 아니라 id/계좌/이체 키만 읽는 커서 조회용 프로젝션. */
    interface PendingTransactionView {
        Long getId();
        Long getAccountId();
        String getTransferId();
    }

    /**
     * 커서 기반 스트리밍 조회: id가 afterId보다 큰 PENDING 거래를 페이지 단위로 읽는다.
     * 전체 엔티티를 메모리에 올리지 않고 처리 단위 구성에 필요한 값만 가져온다.
     */
    @Query("select t.id as id, t.account.id as accountId, t.transferId as transferId "
            + "from Transaction t where t.businessDate = :businessDate and t.status = :status "
            + "and t.id > :afterId order by t.id asc")
    List<PendingTransactionView> findPendingAfter(@Param("businessDate") LocalDate businessDate,
                                                  @Param("status") TransactionStatus status,
                                                  @Param("afterId") Long afterId,
                                                  org.springframework.data.domain.Pageable pageable);

    /** 계좌별 미정산(PENDING) 건수. 실패 목록 조회에서 쓴다. */
    @Query("select t.account.id as accountId, count(t) as pendingCount from Transaction t "
            + "where t.businessDate = :businessDate and t.status = :status and t.account.id in :accountIds "
            + "group by t.account.id")
    List<PendingCountView> countPendingByAccount(@Param("businessDate") LocalDate businessDate,
                                                 @Param("status") TransactionStatus status,
                                                 @Param("accountIds") List<Long> accountIds);

    /**
     * 청크 처리용 일괄 상태 전이. 거래 엔티티를 하나씩 dirty-checking으로 업데이트하는 대신
     * 한 번의 UPDATE로 SETTLED로 바꾼다. PENDING 조건을 함께 걸어, 그 사이 상태가 바뀐
     * 거래가 있으면 갱신 건수가 달라져 호출 쪽이 롤백할 수 있다.
     */
    @Modifying
    @Query("update Transaction t set t.status = :settled, t.settlementBatch = :batch "
            + "where t.id in :ids and t.status = :pending")
    int markSettledBulk(@Param("ids") List<Long> ids, @Param("batch") SettlementBatch batch,
                        @Param("settled") TransactionStatus settled,
                        @Param("pending") TransactionStatus pending);

    interface PendingCountView {
        Long getAccountId();
        long getPendingCount();
    }
}
