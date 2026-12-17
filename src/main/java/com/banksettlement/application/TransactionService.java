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
        return collect(transactionKey, accountId, type, amount, businessDate, null, actor);
    }

    /**
     * 이체 거래 수집. TRANSFER_OUT/TRANSFER_IN에 같은 transferId를 주면 정산 시 쌍으로 묶여
     * 둘 다 반영되거나 둘 다 보류된다. transferId는 이체 유형에만 붙일 수 있다.
     * (transferId 없는 이체 거래는 하위호환을 위해 단독 거래로 취급한다.)
     */
    @Transactional
    public Transaction collect(String transactionKey, Long accountId, TransactionType type,
                               long amount, LocalDate businessDate, String transferId, String actor) {
        String normalizedTransferId = (transferId == null || transferId.isBlank()) ? null : transferId;
        if (normalizedTransferId != null && type != TransactionType.TRANSFER_IN && type != TransactionType.TRANSFER_OUT)
            throw new IllegalArgumentException("transferId는 이체 거래(TRANSFER_IN/TRANSFER_OUT)에만 붙일 수 있습니다.");
        return transactions.findByTransactionKey(transactionKey).orElseGet(() -> {
            Account account = accounts.findById(accountId)
                    .orElseThrow(() -> new NotFoundException("계좌를 찾을 수 없습니다: " + accountId));
            Transaction saved = transactions.save(
                    new Transaction(transactionKey, account, type, amount, businessDate, normalizedTransferId));
            auditLogs.save(new AuditLog(actor, "TRANSACTION_COLLECTED", "TRANSACTION", transactionKey,
                    type + " " + amount + "원, 영업일 " + businessDate
                            + (normalizedTransferId != null ? ", transferId " + normalizedTransferId : "")));
            return saved;
        });
    }
}
