package com.banksettlement.infrastructure;
import com.banksettlement.domain.*;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.time.LocalDate;
import java.util.*;
public interface TransactionRepository extends JpaRepository<Transaction, Long> {
    Optional<Transaction> findByTransactionKey(String transactionKey);
    long countByTransactionKey(String transactionKey);
    long countByStatus(TransactionStatus status);
    /** 해당 영업일의 미정산 잔량. 늦게 들어온 거래가 대사에서 드러나게 하는 데 쓴다. */
    long countByBusinessDateAndStatus(LocalDate businessDate, TransactionStatus status);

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

    /** PENDING 거래를 엔티티 전체가 아니라 id/계좌/이체 키/유형만 읽는 커서 조회용 프로젝션. */
    interface PendingTransactionView {
        Long getId();
        Long getAccountId();
        String getTransferId();
        TransactionType getType();
    }

    /**
     * 단독 거래(transferId 없고 이체 유형도 아닌 거래) 커서 스트리밍.
     * (account_id, id) 순으로 읽으므로 같은 계좌 거래가 연속으로 와서,
     * 전체 id를 메모리에 누적하지 않고 계좌 단위 청크를 흘려보낼 수 있다.
     * 처리된 거래가 SETTLED로 바뀌어도 커서 위치는 흔들리지 않는다.
     */
    @Query("select t.id as id, t.account.id as accountId, t.transferId as transferId, t.type as type "
            + "from Transaction t where t.businessDate = :businessDate and t.status = :status "
            + "and t.transferId is null and t.type not in (:transferTypes) "
            + "and (t.account.id > :afterAccountId "
            + "     or (t.account.id = :afterAccountId and t.id > :afterId)) "
            + "order by t.account.id asc, t.id asc")
    List<PendingTransactionView> findStandalonePendingAfter(
            @Param("businessDate") LocalDate businessDate,
            @Param("status") TransactionStatus status,
            @Param("transferTypes") List<TransactionType> transferTypes,
            @Param("afterAccountId") Long afterAccountId,
            @Param("afterId") Long afterId,
            org.springframework.data.domain.Pageable pageable);

    /**
     * 이체 쌍(transferId 있는 거래) 커서 스트리밍. (transfer_id, id) 순이라
     * 같은 쌍이 연속으로 와서 쌍 단위로 바로 처리할 수 있다.
     */
    @Query("select t.id as id, t.account.id as accountId, t.transferId as transferId, t.type as type "
            + "from Transaction t where t.businessDate = :businessDate and t.status = :status "
            + "and t.transferId is not null "
            + "and (:afterTransferId is null or t.transferId > :afterTransferId "
            + "     or (t.transferId = :afterTransferId and t.id > :afterId)) "
            + "order by t.transferId asc, t.id asc")
    List<PendingTransactionView> findTransferPendingAfter(
            @Param("businessDate") LocalDate businessDate,
            @Param("status") TransactionStatus status,
            @Param("afterTransferId") String afterTransferId,
            @Param("afterId") Long afterId,
            org.springframework.data.domain.Pageable pageable);

    /**
     * transferId 없는 이체 거래(고아 이체 다리) 커서 스트리밍.
     * 한쪽만 정산하면 돈이 생기거나 사라지므로, 단독 청크에 섞지 않고
     * 건별로 보류 사유를 기록하는 경로로 보낸다.
     */
    @Query("select t.id as id, t.account.id as accountId, t.transferId as transferId, t.type as type "
            + "from Transaction t where t.businessDate = :businessDate and t.status = :status "
            + "and t.transferId is null and t.type in (:transferTypes) and t.id > :afterId "
            + "order by t.id asc")
    List<PendingTransactionView> findOrphanTransferPendingAfter(
            @Param("businessDate") LocalDate businessDate,
            @Param("status") TransactionStatus status,
            @Param("transferTypes") List<TransactionType> transferTypes,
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
     * 계좌 잠금 뒤 거래 상태를 DB에서 다시 읽는 프로젝션.
     * 엔티티는 영속성 컨텍스트에 낡은 PENDING 상태로 남아 있을 수 있어,
     * 동시 배치의 반영 여부를 이 조회로 확인한다(이중 반영 방지).
     */
    @Query("select t.id as id, t.status as status from Transaction t where t.id in :ids")
    List<TransactionStatusView> findStatusesByIds(@Param("ids") List<Long> ids);

    /** 대사 집계: 이 배치로 정산된 거래의 계좌별 부호 합계와 건수(전건 로딩 없이). */
    @Query("select t.account.id as accountId, t.account.accountNumber as accountNumber, "
            + "coalesce(sum(case when t.type in (:positiveTypes) then t.amount else -t.amount end), 0) as netAmount, "
            + "count(t) as transactionCount "
            + "from Transaction t where t.settlementBatch.id = :batchId "
            + "group by t.account.id, t.account.accountNumber")
    List<AccountNetView> sumSettledByAccount(@Param("batchId") Long batchId,
                                             @Param("positiveTypes") List<TransactionType> positiveTypes);

    /** 대사 집계: 해당 영업일 실시간 반영분의 건수와 순액(쌍이면 순액 0). */
    @Query("select count(t) as transactionCount, "
            + "coalesce(sum(case when t.type in (:positiveTypes) then t.amount else -t.amount end), 0) as netAmount "
            + "from Transaction t where t.businessDate = :businessDate and t.channel = :channel")
    RealtimeTotalsView sumRealtimeTotals(@Param("businessDate") LocalDate businessDate,
                                         @Param("channel") TransactionChannel channel,
                                         @Param("positiveTypes") List<TransactionType> positiveTypes);

    /**
     * 일괄 상태 전이. 거래 엔티티를 하나씩 dirty-checking으로 업데이트하는 대신
     * 한 번의 UPDATE로 SETTLED로 바꾼다. PENDING 조건을 함께 걸어, 그 사이 상태가 바뀐
     * 거래가 있으면 갱신 건수가 달라져 호출 쪽이 롤백할 수 있다.
     * IN 목록이 바인드 파라미터 한계를 넘지 않게 호출 쪽이 1000건 단위로 나눠 부른다.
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

    interface TransactionStatusView {
        Long getId();
        TransactionStatus getStatus();
    }

    interface AccountNetView {
        Long getAccountId();
        String getAccountNumber();
        long getNetAmount();
        long getTransactionCount();
    }

    interface RealtimeTotalsView {
        long getTransactionCount();
        long getNetAmount();
    }
}
