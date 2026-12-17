package com.banksettlement.domain;
import jakarta.persistence.*;
import java.time.*;
@Entity @Table(name = "transactions",
    uniqueConstraints = @UniqueConstraint(name = "uq_transaction_key", columnNames = "transaction_key"),
    indexes = {@Index(name = "idx_tx_date_status", columnList = "business_date,status"),
               @Index(name = "idx_tx_transfer", columnList = "transfer_id")})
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
     * transferId가 없는 거래(입출금, 또는 하위호환용 단독 이체 거래)는 계좌 단위로 정산된다.
     */
    @Column(name = "transfer_id", length = 80) private String transferId;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private TransactionStatus status = TransactionStatus.PENDING;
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
    public long signedAmount() { return type.signedAmount(amount); }
    public boolean isTransferLeg() { return transferId != null; }
    public void markSettled(SettlementBatch batch) {
        if (status == TransactionStatus.SETTLED) throw new IllegalStateException("이미 정산된 거래입니다: " + transactionKey);
        this.status = TransactionStatus.SETTLED; this.settlementBatch = batch;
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
    public SettlementBatch getSettlementBatch() { return settlementBatch; }
}
