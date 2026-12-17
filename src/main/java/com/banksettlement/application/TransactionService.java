package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDate;
@Service
public class TransactionService {
    private final TransactionRepository transactions; private final AccountRepository accounts;
    private final AuditLogRepository auditLogs; private final BusinessCalendar calendar;
    public TransactionService(TransactionRepository transactions, AccountRepository accounts,
                              AuditLogRepository auditLogs, BusinessCalendar calendar) {
        this.transactions = transactions; this.accounts = accounts;
        this.auditLogs = auditLogs; this.calendar = calendar;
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
        return collect(transactionKey, accountId, type, amount, businessDate, transferId, actor, null, null);
    }

    /** 상대 이름·메모까지 남기는 수집. 거래내역 화면이 "출금"이 아닌 실제 상대/적요를 보여준다. */
    @Transactional
    public Transaction collect(String transactionKey, Long accountId, TransactionType type,
                               long amount, LocalDate businessDate, String transferId, String actor,
                               String counterpartyName, String memo) {
        String normalizedTransferId = (transferId == null || transferId.isBlank()) ? null : transferId;
        if (normalizedTransferId != null && type != TransactionType.TRANSFER_IN && type != TransactionType.TRANSFER_OUT)
            throw new IllegalArgumentException("transferId는 이체 거래(TRANSFER_IN/TRANSFER_OUT)에만 붙일 수 있습니다.");
        return transactions.findByTransactionKey(transactionKey).orElseGet(() -> {
            Account account = accounts.findById(accountId)
                    .orElseThrow(() -> new NotFoundException("계좌를 찾을 수 없습니다: " + accountId));
            // 주말·공휴일 거래는 다음 영업일로 이월한다. 원래 요청일은 추적용으로 보존한다.
            LocalDate effectiveDate = calendar.rollForward(businessDate);
            Transaction transaction = new Transaction(transactionKey, account, type, amount,
                    effectiveDate, businessDate, normalizedTransferId);
            transaction.describe(counterpartyName, memo);
            Transaction saved = transactions.save(transaction);
            auditLogs.save(new AuditLog(actor, "TRANSACTION_COLLECTED", "TRANSACTION", transactionKey,
                    type + " " + amount + "원, 영업일 " + effectiveDate
                            + (effectiveDate.equals(businessDate) ? ""
                               : " (요청일 " + businessDate + "가 영업일이 아니어서 이월)")
                            + (normalizedTransferId != null ? ", transferId " + normalizedTransferId : "")));
            return saved;
        });
    }
}
