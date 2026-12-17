package com.banksettlement.domain;
import jakarta.persistence.*;
import java.time.*;
@Entity @Table(name = "transactions",
    uniqueConstraints = @UniqueConstraint(name = "uq_transaction_key", columnNames = "transaction_key"),
    indexes = @Index(name = "idx_tx_date_status", columnList = "business_date,status"))
public class Transaction {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    /** 수집 멱등성 키. 같은 거래가 두 번 들어와도 한 건만 적재된다. */
    @Column(name = "transaction_key", nullable = false, length = 80) private String transactionKey;
    @ManyToOne(fetch = FetchType.LAZY, optional = false) private Account account;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private TransactionType type;
    @Column(nullable = false) private long amount;
    @Column(name = "business_date", nullable = false) private LocalDate businessDate;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private TransactionStatus status = TransactionStatus.PENDING;
    @ManyToOne(fetch = FetchType.LAZY) private SettlementBatch settlementBatch;
    @Column(nullable = false) private Instant createdAt = Instant.now();
    protected Transaction() {}
    public Transaction(String transactionKey, Account account, TransactionType type, long amount, LocalDate businessDate) {
        if (amount <= 0) throw new IllegalArgumentException("거래 금액은 1원 이상이어야 합니다.");
        this.transactionKey = transactionKey; this.account = account; this.type = type;
        this.amount = amount; this.businessDate = businessDate;
    }
    public long signedAmount() { return type.signedAmount(amount); }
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
    public TransactionStatus getStatus() { return status; }
    public SettlementBatch getSettlementBatch() { return settlementBatch; }
}
