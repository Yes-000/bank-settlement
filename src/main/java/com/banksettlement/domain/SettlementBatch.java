package com.banksettlement.domain;
import jakarta.persistence.*;
import java.time.*;
@Entity @Table(name = "settlement_batches",
    uniqueConstraints = @UniqueConstraint(name = "uq_settlement_key", columnNames = "settlement_key"))
public class SettlementBatch {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    /** 정산 멱등성 키(예: 2026-12-17-DAILY). 같은 키로는 배치가 하나만 생긴다. */
    @Column(name = "settlement_key", nullable = false, length = 80) private String settlementKey;
    @Column(nullable = false) private LocalDate businessDate;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private SettlementStatus status = SettlementStatus.READY;
    @Column(nullable = false) private long totalNetAmount;
    @Column(nullable = false) private int settledTransactionCount;
    @Column(nullable = false) private int failedAccountCount;
    private Instant startedAt; private Instant completedAt;
    @Version private long version;
    protected SettlementBatch() {}
    public SettlementBatch(String settlementKey, LocalDate businessDate) {
        this.settlementKey = settlementKey; this.businessDate = businessDate;
    }
    public void start() {
        if (status == SettlementStatus.RUNNING) throw new IllegalStateException("이미 실행 중인 정산입니다: " + settlementKey);
        if (status == SettlementStatus.COMPLETED) throw new IllegalStateException("이미 완료된 정산입니다: " + settlementKey);
        status = SettlementStatus.RUNNING; startedAt = Instant.now();
    }
    public void finish(long totalNetAmount, int settledCount, int failedAccounts) {
        this.totalNetAmount = totalNetAmount; this.settledTransactionCount = settledCount;
        this.failedAccountCount = failedAccounts;
        this.status = failedAccounts == 0 ? SettlementStatus.COMPLETED : SettlementStatus.PARTIALLY_FAILED;
        this.completedAt = Instant.now();
    }
    public boolean isCompleted() { return status == SettlementStatus.COMPLETED; }
    public Long getId() { return id; }
    public String getSettlementKey() { return settlementKey; }
    public LocalDate getBusinessDate() { return businessDate; }
    public SettlementStatus getStatus() { return status; }
    public long getTotalNetAmount() { return totalNetAmount; }
    public int getSettledTransactionCount() { return settledTransactionCount; }
    public int getFailedAccountCount() { return failedAccountCount; }
    public Instant getStartedAt() { return startedAt; }
    public Instant getCompletedAt() { return completedAt; }
}
