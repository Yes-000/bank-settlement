package com.banksettlement.infrastructure;
import com.banksettlement.domain.*;
import org.springframework.data.jpa.repository.*;
import java.util.*;
public interface TransferRiskFlagRepository extends JpaRepository<TransferRiskFlag, Long> {
    @Query("select f from TransferRiskFlag f join fetch f.transfer join fetch f.account "
            + "order by f.id desc")
    List<TransferRiskFlag> findRecent(org.springframework.data.domain.Pageable pageable);
    @Query("select f from TransferRiskFlag f join fetch f.transfer join fetch f.account "
            + "where f.account.id = :accountId order by f.id desc")
    List<TransferRiskFlag> findRecentByAccountId(
            @org.springframework.data.repository.query.Param("accountId") Long accountId,
            org.springframework.data.domain.Pageable pageable);
    List<TransferRiskFlag> findByTransferIdOrderByIdAsc(Long transferId);
}
