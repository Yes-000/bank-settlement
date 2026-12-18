package com.banksettlement.domain;
import jakarta.persistence.*;
import java.time.Instant;
/**
 * 계좌 단위 정산 결과. (배치, 계좌) 유니크로 같은 계좌가 한 배치에서 두 번 반영되는 것을 막는다.
 *
 * netAmount/transactionCount는 이 배치에서 이 계좌에 "실제로 반영된" 누적값이다.
 * 한 계좌가 단독 거래 단위와 이체 단위 등 여러 처리 단위에 걸쳐 정산될 수 있고,
 * 일부 단위만 실패할 수 있으므로, 실패한 시도의 금액은 netAmount에 넣지 않는다.
 * 그래야 부분 실패 상태에서도 entry 순액과 정산 완료 거래 합계가 대사(reconciliation)에서 맞는다.
 *
 * balanceBefore는 첫 성공 반영 직전 잔액, balanceAfter는 마지막 성공 반영 직후 잔액이다.
 * 처리 단위 사이에 실시간 이체 같은 다른 반영이 끼면 balanceAfter-balanceBefore는
 * 순액과 달라지는 게 정상이라 대사 기준으로 쓰지 않는다. 대신 appliedDelta에
 * 처리 단위마다 실제 잔액 변화량(after-before)을 누적해 순액과 대사한다.
 */
@Entity @Table(name = "settlement_entries",
    uniqueConstraints = @UniqueConstraint(name = "uq_entry_batch_account", columnNames = {"batch_id", "account_id"}),
    indexes = @Index(name = "idx_entry_account", columnList = "account_id"))
public class SettlementEntry {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "batch_id") private SettlementBatch batch;
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "account_id") private Account account;
    @Column(nullable = false) private long netAmount;
    /** 처리 단위별 실제 잔액 변화량의 누적값. 실시간 이체가 끼어도 순액과 같아야 한다. */
    @Column(name = "applied_delta", nullable = false) private long appliedDelta;
    @Column(nullable = false) private int transactionCount;
    @Column(nullable = false) private long balanceBefore;
    @Column(nullable = false) private long balanceAfter;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private EntryStatus status;
    @Column(length = 500) private String failureReason;
    /** 이 계좌가 이 배치에서 실패로 기록된 횟수(재처리 이력). */
    @Column(nullable = false) private int failureCount;
    private Instant lastFailedAt;
    protected SettlementEntry() {}
    public SettlementEntry(SettlementBatch batch, Account account) { this.batch = batch; this.account = account; }

    /** 성공한 처리 단위를 누적한다. */
    public void recordSuccess(long netAmount, int count, long before, long after) {
        if (this.transactionCount == 0) this.balanceBefore = before;
        this.netAmount = Math.addExact(this.netAmount, netAmount);
        this.appliedDelta = Math.addExact(this.appliedDelta, Math.subtractExact(after, before));
        this.transactionCount += count;
        this.balanceAfter = after;
        this.status = EntryStatus.SUCCESS; this.failureReason = null;
    }
    /**
     * 실패한 처리 단위를 기록한다. 반영된 금액이 없으므로 누적 순액/건수는 건드리지 않고,
     * 아직 한 번도 성공한 적 없으면 잔액 구간을 현재 잔액으로 맞춰 둔다.
     * 최종 SUCCESS/FAILED 판정은 배치 실행이 끝날 때 BatchClaimer가 확정한다
     * (같은 실행에서 다른 단위가 성공했다고 실패 사실이 덮이면 안 되기 때문).
     */
    public void recordFailure(long currentBalance, String reason, Instant now) {
        if (this.transactionCount == 0) {
            this.balanceBefore = currentBalance; this.balanceAfter = currentBalance;
        }
        this.status = EntryStatus.FAILED; this.failureReason = reason;
        this.failureCount++; this.lastFailedAt = now;
    }
    /** 실행 종료 시점의 최종 판정. */
    public void markFinalStatus(boolean success) {
        this.status = success ? EntryStatus.SUCCESS : EntryStatus.FAILED;
        if (success) this.failureReason = null;
    }
    public Long getId() { return id; }
    public SettlementBatch getBatch() { return batch; }
    public Account getAccount() { return account; }
    public long getNetAmount() { return netAmount; }
    public long getAppliedDelta() { return appliedDelta; }
    public int getTransactionCount() { return transactionCount; }
    public long getBalanceBefore() { return balanceBefore; }
    public long getBalanceAfter() { return balanceAfter; }
    public EntryStatus getStatus() { return status; }
    public String getFailureReason() { return failureReason; }
    public int getFailureCount() { return failureCount; }
    public Instant getLastFailedAt() { return lastFailedAt; }
}
