package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
@Service
public class TransactionService {
    /** 수집 거래 1건 금액 상한(100억원). 비정상 금액이 잔액 계산을 오염시키지 않게 막는다. */
    public static final long MAX_AMOUNT = 10_000_000_000L;

    private final TransactionRepository transactions; private final AccountRepository accounts;
    private final AuditLogRepository auditLogs; private final BusinessCalendar calendar;
    private final EntityManager entityManager;
    public TransactionService(TransactionRepository transactions, AccountRepository accounts,
                              AuditLogRepository auditLogs, BusinessCalendar calendar,
                              EntityManager entityManager) {
        this.transactions = transactions; this.accounts = accounts;
        this.auditLogs = auditLogs; this.calendar = calendar;
        this.entityManager = entityManager;
    }
    /**
     * 거래 수집. transactionKey가 이미 있으면 새로 적재하지 않고 기존 거래를 돌려준다(수집 멱등성).
     * 동시 수집 경합은 DB 유니크 제약이 최종 방어선이고, 위반은 전역 핸들러가 409로 응답한다.
     */
    @Transactional
    public Transaction collect(String transactionKey, Long accountId, TransactionType type,
                               long amount, LocalDate businessDate, String actor) {
        return collect(transactionKey, accountId, type, amount, businessDate, null, actor);
    }

    /**
     * 이체 거래 수집. TRANSFER_OUT/TRANSFER_IN은 같은 transferId로 쌍을 이뤄야 하며,
     * transferId 없는 이체 거래는 상대 없이 한쪽만 정산될 수 있어 수집 단계에서 거부한다
     * (ECC 감사 중요6). transferId는 이체 유형에만 붙일 수 있다.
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
        validate(transactionKey, accountId, type, amount, businessDate,
                normalizedTransferId, counterpartyName, memo);

        // 같은 키 재수집: 내용이 같으면 기존 거래를 돌려주고, 다르면 조용히 성공으로
        // 위장하지 않고 409로 거부한다(ECC 감사 중요4). 금액·계좌가 다른데 기존 거래를
        // 돌려주면 새 거래(예: 출금)가 소리 없이 사라진다.
        Optional<Transaction> existing = transactions.findByTransactionKey(transactionKey);
        if (existing.isPresent()) {
            assertSameContent(existing.get(), accountId, type, amount, normalizedTransferId);
            return existing.get();
        }

        Account account = accounts.findById(accountId)
                .orElseThrow(() -> new NotFoundException("계좌를 찾을 수 없습니다: " + accountId));
        // 주말·공휴일 거래는 다음 영업일로 이월한다. 원래 요청일은 추적용으로 보존한다.
        LocalDate effectiveDate = calendar.rollForward(businessDate);
        if (normalizedTransferId != null) assertPairBusinessDate(normalizedTransferId, effectiveDate);

        Transaction transaction = new Transaction(transactionKey, account, type, amount,
                effectiveDate, businessDate, normalizedTransferId);
        transaction.describe(counterpartyName, memo);
        // saveAndFlush로 동시 수집의 유니크 위반을 여기서 드러낸다(전역 핸들러가 409로 응답).
        Transaction saved = transactions.saveAndFlush(transaction);
        auditLogs.save(new AuditLog(actor, "TRANSACTION_COLLECTED", "TRANSACTION", transactionKey,
                type + " " + amount + "원, 영업일 " + effectiveDate
                        + (effectiveDate.equals(businessDate) ? ""
                           : " (요청일 " + businessDate + "가 영업일이 아니어서 이월)")
                        + (normalizedTransferId != null ? ", transferId " + normalizedTransferId : "")));
        return saved;
    }

    private void validate(String transactionKey, Long accountId, TransactionType type, long amount,
                          LocalDate businessDate, String transferId,
                          String counterpartyName, String memo) {
        if (transactionKey == null || transactionKey.isBlank() || transactionKey.length() > 80)
            throw new IllegalArgumentException("거래 키가 올바르지 않습니다.");
        if (accountId == null) throw new IllegalArgumentException("계좌가 필요합니다.");
        if (type == null) throw new IllegalArgumentException("거래 유형이 필요합니다.");
        if (amount < 1 || amount > MAX_AMOUNT)
            throw new IllegalArgumentException("거래 금액이 허용 범위를 벗어났습니다.");
        if (businessDate == null) throw new IllegalArgumentException("영업일이 필요합니다.");
        if (transferId != null && transferId.length() > 80)
            throw new IllegalArgumentException("transferId가 올바르지 않습니다.");
        boolean transferType = type == TransactionType.TRANSFER_IN || type == TransactionType.TRANSFER_OUT;
        if (transferType && transferId == null)
            throw new IllegalArgumentException(
                    "이체 거래(TRANSFER_IN/TRANSFER_OUT)는 쌍을 묶을 transferId가 필요합니다.");
        if (!transferType && transferId != null)
            throw new IllegalArgumentException("transferId는 이체 거래(TRANSFER_IN/TRANSFER_OUT)에만 붙일 수 있습니다.");
        if (counterpartyName != null && counterpartyName.length() > 100)
            throw new IllegalArgumentException("상대 이름이 너무 깁니다.");
        if (memo != null && memo.length() > 200)
            throw new IllegalArgumentException("메모가 너무 깁니다.");
    }

    /**
     * 멱등성 키 재사용 시 내용 일치 검사. 돈에 영향을 주는 필드(계좌·유형·금액·transferId)가
     * 다르면 충돌이다. 영업일·상대 이름·메모는 표시/귀속 메타데이터라 비교하지 않고
     * 원래 수집된 값을 유지한다(데모 시드 재실행처럼 같은 거래를 다시 보내는 경우 허용).
     */
    private void assertSameContent(Transaction existing, Long accountId, TransactionType type,
                                   long amount, String transferId) {
        boolean same = existing.getAccount().getId().equals(accountId)
                && existing.getType() == type
                && existing.getAmount() == amount
                && Objects.equals(existing.getTransferId(), transferId);
        if (!same) throw new IdempotencyConflictException(existing.getTransactionKey());
    }

    /**
     * 이체 쌍의 영업일 일치 검사(ECC 감사 중요6). 이미 수집된 상대 거래와 이월 후 영업일이
     * 다르면 쌍이 영원히 PENDING으로 남아 배치 완료·역분개를 막으므로 수집 시점에 거부한다.
     * 금액 불일치 같은 다른 쌍 오류는 정산 단계 보류로 처리하는 기존 동작을 유지한다.
     */
    private void assertPairBusinessDate(String transferId, LocalDate effectiveDate) {
        List<Transaction> legs = entityManager
                .createQuery("select t from Transaction t where t.transferId = :transferId",
                        Transaction.class)
                .setParameter("transferId", transferId)
                .getResultList();
        boolean mismatched = legs.stream()
                .anyMatch(leg -> !leg.getBusinessDate().equals(effectiveDate));
        if (mismatched)
            throw new IllegalArgumentException("이체 쌍의 영업일이 서로 다릅니다. 같은 영업일로 수집하세요.");
    }
}
