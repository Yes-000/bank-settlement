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
    /**
     * 현재 실행의 소유권 토큰(fencing). claim할 때마다 새 토큰을 발급하고,
     * heartbeat/finish는 RUNNING이면서 토큰이 일치할 때만 허용한다.
     * stale 판정된 옛 실행이 뒤늦게 finish를 호출해도, 그 사이 완료·역분개된
     * 배치를 되살릴 수 없다. 실행이 끝나면 비운다.
     */
    @Column(name = "execution_token", length = 64) private String executionToken;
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
    public void start(Instant now, String executionToken) {
        if (status == SettlementStatus.RUNNING) throw new IllegalStateException("이미 실행 중인 정산입니다: " + settlementKey);
        if (status == SettlementStatus.COMPLETED) throw new IllegalStateException("이미 완료된 정산입니다: " + settlementKey);
        if (status == SettlementStatus.REVERSED) throw new IllegalStateException("역분개된 정산은 다시 실행할 수 없습니다: " + settlementKey);
        status = SettlementStatus.RUNNING; startedAt = now; heartbeatAt = now;
        this.executionToken = executionToken;
    }
    /**
     * 완료 후 같은 영업일로 늦게 들어온 거래를 추가 정산하기 위해 다시 연다.
     * 완료된 배치를 재실행했을 때 미정산 거래가 있을 때만 BatchClaimer가 호출한다.
     * entry는 계좌 단위 누적값이라 추가분만 이어서 반영되고, 역분개도 전체를 되돌린다.
     */
    public void reopenForLateTransactions(Instant now, String executionToken) {
        if (status != SettlementStatus.COMPLETED)
            throw new IllegalStateException("완료된 정산만 추가 정산으로 다시 열 수 있습니다: " + settlementKey + " (" + status + ")");
        status = SettlementStatus.RUNNING; startedAt = now; heartbeatAt = now;
        this.executionToken = executionToken;
    }
    /**
     * 하트비트가 끊긴 RUNNING 배치를 이어받아 재개한다. 새 실행 토큰을 발급하므로
     * 옛 실행의 heartbeat/finish는 이후 소유권 검사에서 거부된다.
     * 이미 반영된 거래는 SETTLED 상태라 다시 처리되지 않으므로 중복 반영이 없다.
     */
    public void resumeStale(Instant now, String executionToken) {
        if (status != SettlementStatus.RUNNING)
            throw new IllegalStateException("RUNNING 배치가 아닙니다: " + settlementKey + " (" + status + ")");
        recoveryCount++; lastRecoveredAt = now; heartbeatAt = now;
        this.executionToken = executionToken;
    }
    /** 하트비트가 타임아웃보다 오래 끊겼는가. 하트비트가 없으면(구 데이터) 죽었다고 단정하지 않는다. */
    public boolean isHeartbeatStale(Instant now, Duration timeout) {
        return status == SettlementStatus.RUNNING && heartbeatAt != null
                && heartbeatAt.plus(timeout).isBefore(now);
    }
    /** 이 토큰이 현재 실행의 소유자인가(fencing 검사). */
    public boolean isExecutionOwner(String token) {
        return status == SettlementStatus.RUNNING && token != null && token.equals(executionToken);
    }
    public void finish(long totalNetAmount, int settledCount, int failedAccounts, Instant now) {
        if (status != SettlementStatus.RUNNING)
            throw new IllegalStateException("실행 중인 정산만 종료할 수 있습니다: " + settlementKey + " (" + status + ")");
        this.totalNetAmount = totalNetAmount; this.settledTransactionCount = settledCount;
        this.failedAccountCount = failedAccounts;
        this.status = failedAccounts == 0 ? SettlementStatus.COMPLETED : SettlementStatus.PARTIALLY_FAILED;
        this.completedAt = now;
        this.executionToken = null;
    }
    public void markReversed(String actor, String reason, Instant now) {
        if (status != SettlementStatus.COMPLETED)
            throw new IllegalStateException("완료된 정산만 역분개할 수 있습니다. 현재 상태: " + status);
        this.status = SettlementStatus.REVERSED;
        this.reversedAt = now; this.reversedBy = actor; this.reversalReason = reason;
        this.executionToken = null;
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
    // 실행 토큰은 소유권 검사용 내부 값이라 getter로 노출하지 않는다.
    public int getRecoveryCount() { return recoveryCount; }
    public Instant getLastRecoveredAt() { return lastRecoveredAt; }
    public Instant getCompletedAt() { return completedAt; }
    public Instant getReversedAt() { return reversedAt; }
    public String getReversedBy() { return reversedBy; }
    public String getReversalReason() { return reversalReason; }
}
