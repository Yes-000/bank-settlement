package com.banksettlement.domain;
import jakarta.persistence.*;
import java.time.Instant;
/**
 * 역분개(반대 분개) 기록. 정산을 취소할 때 원래 entry와 거래를 지우거나 고치지 않고,
 * 원래 순액의 반대 금액을 새 분개로 남겨 잔액을 원복한다. 회계에서 역분개를 쓰는 이유와 같다:
 * "무엇이 일어났고, 왜 되돌렸는지"가 기록에 그대로 남아야 한다.
 *
 * original_entry_id 유니크가 역분개 멱등성의 최종 방어선이다.
 * 같은 entry에 대한 역분개는 DB 수준에서 두 개가 생길 수 없다.
 */
@Entity @Table(name = "reversal_entries",
    uniqueConstraints = @UniqueConstraint(name = "uq_reversal_original_entry", columnNames = "original_entry_id"))
public class ReversalEntry {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "batch_id") private SettlementBatch batch;
    @OneToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "original_entry_id") private SettlementEntry originalEntry;
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "account_id") private Account account;
    /** 원래 entry 순액의 반대 부호 금액. */
    @Column(nullable = false) private long netAmount;
    @Column(nullable = false) private long balanceBefore;
    @Column(nullable = false) private long balanceAfter;
    @Column(nullable = false, length = 50) private String actor;
    @Column(nullable = false, length = 500) private String reason;
    @Column(nullable = false) private Instant createdAt = Instant.now();
    protected ReversalEntry() {}
    public ReversalEntry(SettlementBatch batch, SettlementEntry originalEntry, Account account,
                         long netAmount, long balanceBefore, long balanceAfter, String actor, String reason) {
        this.batch = batch; this.originalEntry = originalEntry; this.account = account;
        this.netAmount = netAmount; this.balanceBefore = balanceBefore; this.balanceAfter = balanceAfter;
        this.actor = actor; this.reason = reason;
    }
    public Long getId() { return id; }
    public SettlementBatch getBatch() { return batch; }
    public SettlementEntry getOriginalEntry() { return originalEntry; }
    public Account getAccount() { return account; }
    public long getNetAmount() { return netAmount; }
    public long getBalanceBefore() { return balanceBefore; }
    public long getBalanceAfter() { return balanceAfter; }
    public String getActor() { return actor; }
    public String getReason() { return reason; }
    public Instant getCreatedAt() { return createdAt; }
}
