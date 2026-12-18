package com.banksettlement.infrastructure;
import com.banksettlement.domain.*;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.util.*;
import org.springframework.data.domain.Pageable;
public interface AccountRepository extends JpaRepository<Account, Long> {
    Optional<Account> findByAccountNumber(String accountNumber);
    List<Account> findAllByOrderByIdAsc(Pageable pageable);
    @Lock(LockModeType.PESSIMISTIC_WRITE) @Query("select a from Account a where a.id = :id")
    Optional<Account> findByIdForUpdate(@Param("id") Long id);
    /**
     * 일괄 잠금. id 오름차순으로 잠가 교착을 피한다.
     * IN 목록이 바인드 파라미터 한계를 넘지 않게 호출 쪽이 1000건 단위로 나눠 부른다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.id in :ids order by a.id asc")
    List<Account> findAllByIdForUpdate(@Param("ids") List<Long> ids);
}
