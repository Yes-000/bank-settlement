package com.banksettlement.domain;
import jakarta.persistence.*;
import java.time.*;
@Entity @Table(name = "transactions",
    uniqueConstraints = @UniqueConstraint(name = "uq_transaction_key", columnNames = "transaction_key"),
    indexes = {@Index(name = "idx_tx_date_status", columnList = "business_date,status"),
               @Index(name = "idx_tx_transfer", columnList = "transfer_id"),
               @Index(name = "idx_tx_account_history", columnList = "account_id,id"),
               @Index(name = "idx_tx_settlement_batch", columnList = "settlement_batch_id")})
public class Transaction {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    /** 수집 멱등성 키. 같은 거래가 두 번 들어와도 한 건만 적재된다. */
    @Column(name = "transaction_key", nullable = false, length = 80) private String transactionKey;
    @ManyToOne(fetch = FetchType.LAZY, optional = false) private Account account;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private TransactionType type;
    @Column(nullable = false) private long amount;
    /** 정산 대상 영업일. 주말·공휴일에 수집된 거래는 다음 영업일로 이월된 날짜가 들어간다. */
    @Column(name = "business_date", nullable = false) private LocalDate businessDate;
    /** 수집 시 요청된 원래 날짜. 이월됐는지를 추적하기 위해 보존한다. */
    @Column(name = "requested_date") private LocalDate requestedDate;
    /**
     * 이체 쌍을 묶는 키. TRANSFER_OUT과 TRANSFER_IN이 같은 transferId를 가지면
     * 정산 시 둘 다 반영되거나 둘 다 보류된다(이체 원자성).
     * transferId 없는 이체 거래(TRANSFER_IN/OUT)는 상대 쌍을 확인할 수 없어
     * 정산 단계에서 한쪽만 반영하지 않고 보류한다(실패 사유를 entry에 기록).
     */
    @Column(name = "transfer_id", length = 80) private String transferId;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private TransactionStatus status = TransactionStatus.PENDING;
    /**
     * 반영 경로. REALTIME 거래는 잔액이 이미 반영된 채 SETTLED로 기록되므로
     * 밤 정산 배치가 다시 반영하지 않는다. 대사에서는 이 값으로 실시간분을 따로 검증한다.
     */
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20)
    private TransactionChannel channel = TransactionChannel.COLLECTED;
    /** 실시간 반영 직후 잔액(거래내역 표시용). 배치 정산 거래는 계좌 단위 순액만 있어 null이다. */
    @Column(name = "balance_after") private Long balanceAfter;
    /** 실시간 이체의 상대 계좌. 거래내역에서 상대방을 보여주기 위해 기록한다. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "counterparty_account_id") private Account counterpartyAccount;
    /** 거래내역에 보여줄 상대 이름. 수집 거래(급여·카드 등)는 계좌 FK가 없어 이름으로 남긴다. */
    @Column(name = "counterparty_name", length = 100) private String counterpartyName;
    /** 거래 메모/적요. 내역에서 거래 맥락을 보여준다. */
    @Column(length = 200) private String memo;
    @ManyToOne(fetch = FetchType.LAZY) private SettlementBatch settlementBatch;
    @Column(nullable = false) private Instant createdAt = Instant.now();
    protected Transaction() {}
    public Transaction(String transactionKey, Account account, TransactionType type, long amount, LocalDate businessDate) {
        this(transactionKey, account, type, amount, businessDate, null);
    }
    public Transaction(String transactionKey, Account account, TransactionType type, long amount,
                       LocalDate businessDate, String transferId) {
        this(transactionKey, account, type, amount, businessDate, businessDate, transferId);
    }
    public Transaction(String transactionKey, Account account, TransactionType type, long amount,
                       LocalDate businessDate, LocalDate requestedDate, String transferId) {
        if (amount <= 0) throw new IllegalArgumentException("거래 금액은 1원 이상이어야 합니다.");
        this.transactionKey = transactionKey; this.account = account; this.type = type;
        this.amount = amount; this.businessDate = businessDate; this.requestedDate = requestedDate;
        this.transferId = transferId;
    }
    public void describe(String counterpartyName, String memo) {
        this.counterpartyName = blankToNull(counterpartyName);
        this.memo = blankToNull(memo);
    }
    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
    public long signedAmount() { return type.signedAmount(amount); }
    public boolean isTransferLeg() { return transferId != null; }
    public boolean isTransferType() {
        return type == TransactionType.TRANSFER_IN || type == TransactionType.TRANSFER_OUT;
    }
    /** 이체 유형인데 쌍을 묶을 transferId가 없는 거래. 단독으로 정산하면 돈이 생기거나 사라진다. */
    public boolean isOrphanTransferLeg() { return isTransferType() && transferId == null; }
    public void markSettled(SettlementBatch batch) {
        if (status == TransactionStatus.SETTLED) throw new IllegalStateException("이미 정산된 거래입니다: " + transactionKey);
        this.status = TransactionStatus.SETTLED; this.settlementBatch = batch;
    }
    /**
     * 실시간 이체 거래 행 생성. 잔액은 호출 쪽이 같은 트랜잭션에서 이미 반영했고,
     * 이 행은 반영 완료(SETTLED) 상태로 기록돼 정산 배치가 건너뛴다.
     */
    public static Transaction realtime(String transactionKey, Account account, TransactionType type, long amount,
                                       LocalDate businessDate, LocalDate requestedDate, String transferId,
                                       Account counterpartyAccount, long balanceAfter, Instant createdAt,
                                       String memo) {
        Transaction tx = new Transaction(transactionKey, account, type, amount, businessDate, requestedDate, transferId);
        tx.status = TransactionStatus.SETTLED;
        tx.channel = TransactionChannel.REALTIME;
        tx.counterpartyAccount = counterpartyAccount;
        tx.describe(counterpartyAccount == null ? null : counterpartyAccount.getOwnerName(), memo);
        tx.balanceAfter = balanceAfter;
        tx.createdAt = createdAt;
        return tx;
    }
    public Long getId() { return id; }
    public String getTransactionKey() { return transactionKey; }
    public Account getAccount() { return account; }
    public TransactionType getType() { return type; }
    public long getAmount() { return amount; }
    public LocalDate getBusinessDate() { return businessDate; }
    public LocalDate getRequestedDate() { return requestedDate; }
    public String getTransferId() { return transferId; }
    public TransactionStatus getStatus() { return status; }
    public TransactionChannel getChannel() { return channel; }
    public Long getBalanceAfter() { return balanceAfter; }
    public Account getCounterpartyAccount() { return counterpartyAccount; }
    public String getCounterpartyName() { return counterpartyName; }
    public String getMemo() { return memo; }
    public Instant getCreatedAt() { return createdAt; }
    public SettlementBatch getSettlementBatch() { return settlementBatch; }
}
