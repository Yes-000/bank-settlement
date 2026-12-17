package com.banksettlement.domain;
import jakarta.persistence.*;
/** 계좌 단위 정산 결과. (배치, 계좌) 유니크로 같은 계좌가 한 배치에서 두 번 반영되는 것을 막는다. */
@Entity @Table(name = "settlement_entries",
    uniqueConstraints = @UniqueConstraint(name = "uq_entry_batch_account", columnNames = {"batch_id", "account_id"}))
public class SettlementEntry {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "batch_id") private SettlementBatch batch;
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "account_id") private Account account;
    @Column(nullable = false) private long netAmount;
    @Column(nullable = false) private int transactionCount;
    @Column(nullable = false) private long balanceBefore;
    @Column(nullable = false) private long balanceAfter;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private EntryStatus status;
    @Column(length = 500) private String failureReason;
    protected SettlementEntry() {}
    public SettlementEntry(SettlementBatch batch, Account account) { this.batch = batch; this.account = account; }
    public void recordSuccess(long netAmount, int count, long before, long after) {
        this.netAmount = netAmount; this.transactionCount = count;
        this.balanceBefore = before; this.balanceAfter = after;
        this.status = EntryStatus.SUCCESS; this.failureReason = null;
    }
    public void recordFailure(long netAmount, int count, long balance, String reason) {
        this.netAmount = netAmount; this.transactionCount = count;
        this.balanceBefore = balance; this.balanceAfter = balance;
        this.status = EntryStatus.FAILED; this.failureReason = reason;
    }
    /** 대사 검증용: 잔액 변화량이 정산 순액과 같은가 */
    public boolean balanceDeltaMatches() { return status == EntryStatus.SUCCESS && balanceAfter - balanceBefore == netAmount; }
    public Long getId() { return id; }
    public SettlementBatch getBatch() { return batch; }
    public Account getAccount() { return account; }
    public long getNetAmount() { return netAmount; }
    public int getTransactionCount() { return transactionCount; }
    public long getBalanceBefore() { return balanceBefore; }
    public long getBalanceAfter() { return balanceAfter; }
    public EntryStatus getStatus() { return status; }
    public String getFailureReason() { return failureReason; }
}
