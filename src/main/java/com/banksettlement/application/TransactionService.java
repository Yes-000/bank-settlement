package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDate;
@Service
public class TransactionService {
    private final TransactionRepository transactions; private final AccountRepository accounts;
    private final AuditLogRepository auditLogs;
    public TransactionService(TransactionRepository transactions, AccountRepository accounts, AuditLogRepository auditLogs) {
        this.transactions = transactions; this.accounts = accounts; this.auditLogs = auditLogs;
    }
    /**
     * 거래 수집. transactionKey가 이미 있으면 새로 적재하지 않고 기존 거래를 돌려준다(수집 멱등성).
     * 동시 수집 경합은 DB 유니크 제약이 최종 방어선이다.
     */
    @Transactional
    public Transaction collect(String transactionKey, Long accountId, TransactionType type,
                               long amount, LocalDate businessDate, String actor) {
        return transactions.findByTransactionKey(transactionKey).orElseGet(() -> {
            Account account = accounts.findById(accountId)
                    .orElseThrow(() -> new NotFoundException("계좌를 찾을 수 없습니다: " + accountId));
            Transaction saved = transactions.save(new Transaction(transactionKey, account, type, amount, businessDate));
            auditLogs.save(new AuditLog(actor, "TRANSACTION_COLLECTED", "TRANSACTION", transactionKey,
                    type + " " + amount + "원, 영업일 " + businessDate));
            return saved;
        });
    }
}
