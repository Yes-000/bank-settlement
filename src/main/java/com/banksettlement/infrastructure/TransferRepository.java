package com.banksettlement.infrastructure;
import com.banksettlement.domain.*;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
public interface TransferRepository extends JpaRepository<Transfer, Long> {
    /** 재전송 응답에서 계좌번호까지 필요하므로 양쪽 계좌를 함께 읽는다(지연 로딩 방지). */
    @Query("select t from Transfer t join fetch t.fromAccount join fetch t.toAccount "
            + "where t.idempotencyKey = :idempotencyKey")
    Optional<Transfer> findByIdempotencyKey(@Param("idempotencyKey") String idempotencyKey);
    /** 1일 한도 판정용: 보내는 계좌의 오늘(달력 날짜) 이체 합계. */
    @Query("select coalesce(sum(t.amount), 0) from Transfer t "
            + "where t.fromAccount.id = :accountId and t.transferDate = :transferDate")
    long sumAmountByFromAccountAndTransferDate(@Param("accountId") Long accountId,
                                               @Param("transferDate") LocalDate transferDate);
    /** 단시간 반복 탐지용: 기준 시각 이후 보내는 계좌의 이체 건수(방금 건 포함). */
    long countByFromAccountIdAndCreatedAtGreaterThanEqual(Long accountId, Instant since);
}
