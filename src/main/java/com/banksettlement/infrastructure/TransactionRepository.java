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
}
