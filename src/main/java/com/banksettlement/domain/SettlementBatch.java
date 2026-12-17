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
    /**
     * 실행 중 하트비트. 실행 주체가 살아 있는 동안 주기적으로 갱신된다.
     * RUNNING인데 하트비트가 타임아웃보다 오래 끊겼으면 실행 주체가 죽은 것으로 보고
     * 다른 실행이 이어받아 재개할 수 있다(RUNNING 복구).
     */
    private Instant heartbeatAt;
    /** 죽은 RUNNING 배치를 이어받아 재개한 횟수. */
    @Column(nullable = false) private int recoveryCount;
    private Instant lastRecoveredAt;
    /** 역분개 기록. 원본 entry/거래는 지우지 않고, 반대 분개(ReversalEntry)를 따로 남긴다. */
    private Instant reversedAt;
    @Column(length = 50) private String reversedBy;
    @Column(length = 500) private String reversalReason;
    @Version private long version;
    protected SettlementBatch() {}
    public SettlementBatch(String settlementKey, LocalDate businessDate) {
        this.settlementKey = settlementKey; this.businessDate = businessDate;
    }
    public void start() { start(Instant.now()); }
    public void start(Instant now) {
        if (status == SettlementStatus.RUNNING) throw new IllegalStateException("이미 실행 중인 정산입니다: " + settlementKey);
        if (status == SettlementStatus.COMPLETED) throw new IllegalStateException("이미 완료된 정산입니다: " + settlementKey);
        if (status == SettlementStatus.REVERSED) throw new IllegalStateException("역분개된 정산은 다시 실행할 수 없습니다: " + settlementKey);
        status = SettlementStatus.RUNNING; startedAt = now; heartbeatAt = now;
    }
    /** 실행 주체가 살아 있음을 알린다. */
    public void touchHeartbeat(Instant now) {
        if (status == SettlementStatus.RUNNING) heartbeatAt = now;
    }
    /**
     * 하트비트가 끊긴 RUNNING 배치를 이어받아 재개한다.
     * 이미 반영된 거래는 SETTLED 상태라 다시 처리되지 않으므로 중복 반영이 없다.
     */
    public void resumeStale(Instant now) {
        if (status != SettlementStatus.RUNNING)
            throw new IllegalStateException("RUNNING 배치가 아닙니다: " + settlementKey + " (" + status + ")");
        recoveryCount++; lastRecoveredAt = now; heartbeatAt = now;
    }
    /** 하트비트가 타임아웃보다 오래 끊겼는가. 하트비트가 없으면(구 데이터) 죽었다고 단정하지 않는다. */
    public boolean isHeartbeatStale(Instant now, java.time.Duration timeout) {
        return status == SettlementStatus.RUNNING && heartbeatAt != null
                && heartbeatAt.plus(timeout).isBefore(now);
    }
    public void finish(long totalNetAmount, int settledCount, int failedAccounts) {
        this.totalNetAmount = totalNetAmount; this.settledTransactionCount = settledCount;
        this.failedAccountCount = failedAccounts;
        this.status = failedAccounts == 0 ? SettlementStatus.COMPLETED : SettlementStatus.PARTIALLY_FAILED;
        this.completedAt = Instant.now();
    }
    public void markReversed(String actor, String reason) {
        if (status != SettlementStatus.COMPLETED)
            throw new IllegalStateException("완료된 정산만 역분개할 수 있습니다. 현재 상태: " + status);
        this.status = SettlementStatus.REVERSED;
        this.reversedAt = Instant.now(); this.reversedBy = actor; this.reversalReason = reason;
    }
    public boolean isCompleted() { return status == SettlementStatus.COMPLETED; }
    public boolean isReversed() { return status == SettlementStatus.REVERSED; }
    public Long getId() { return id; }
    public String getSettlementKey() { return settlementKey; }
    public LocalDate getBusinessDate() { return businessDate; }
    public SettlementStatus getStatus() { return status; }
    public long getTotalNetAmount() { return totalNetAmount; }
    public int getSettledTransactionCount() { return settledTransactionCount; }
    public int getFailedAccountCount() { return failedAccountCount; }
    public Instant getStartedAt() { return startedAt; }
    public Instant getHeartbeatAt() { return heartbeatAt; }
    public int getRecoveryCount() { return recoveryCount; }
    public Instant getLastRecoveredAt() { return lastRecoveredAt; }
    public Instant getCompletedAt() { return completedAt; }
    public Instant getReversedAt() { return reversedAt; }
    public String getReversedBy() { return reversedBy; }
    public String getReversalReason() { return reversalReason; }
}
