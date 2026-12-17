package com.banksettlement.domain;
import jakarta.persistence.*;
import java.time.*;

/**
 * 실시간 이체 원장 한 건.
 *
 * 멱등성의 최종 방어선은 idempotency_key 유니크 제약이다.
 * 같은 키로 재전송되면 새 이체를 만들지 않고 이 기록을 그대로 돌려준다.
 * 잔액 반영, 거래 행(TRANSFER_OUT/IN) 기록, 아웃박스 이벤트 기록이
 * 전부 같은 DB 트랜잭션에서 일어나므로 중간 상태가 노출되지 않는다.
 */
@Entity @Table(name = "transfers",
    uniqueConstraints = @UniqueConstraint(name = "uq_transfer_idempotency_key", columnNames = "idempotency_key"),
    indexes = {@Index(name = "idx_transfer_from_date", columnList = "from_account_id,transfer_date"),
               @Index(name = "idx_transfer_from_created", columnList = "from_account_id,created_at")})
public class Transfer {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(name = "idempotency_key", nullable = false, length = 64) private String idempotencyKey;
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "from_account_id", nullable = false) private Account fromAccount;
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "to_account_id", nullable = false) private Account toAccount;
    @Column(nullable = false) private long amount;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20)
    private TransferStatus status = TransferStatus.COMPLETED;
    @Column(name = "from_balance_after", nullable = false) private long fromBalanceAfter;
    @Column(name = "to_balance_after", nullable = false) private long toBalanceAfter;
    /** 정산 귀속 영업일. 주말·공휴일 이체는 다음 영업일로 이월된 날짜다(거래 행과 같은 규칙). */
    @Column(name = "business_date", nullable = false) private LocalDate businessDate;
    /** 실제 이체한 달력 날짜(Asia/Seoul). 1일 한도는 영업일이 아니라 달력 날짜로 센다. */
    @Column(name = "transfer_date", nullable = false) private LocalDate transferDate;
    @Column(nullable = false, length = 50) private String actor;
    @Column(length = 200) private String memo;
    @Column(nullable = false) private Instant createdAt;
    protected Transfer() {}
    public Transfer(String idempotencyKey, Account fromAccount, Account toAccount, long amount,
                    long fromBalanceAfter, long toBalanceAfter,
                    LocalDate businessDate, LocalDate transferDate, String actor, String memo, Instant createdAt) {
        this.idempotencyKey = idempotencyKey; this.fromAccount = fromAccount; this.toAccount = toAccount;
        this.amount = amount; this.fromBalanceAfter = fromBalanceAfter; this.toBalanceAfter = toBalanceAfter;
        this.businessDate = businessDate; this.transferDate = transferDate;
        this.actor = actor; this.memo = memo; this.createdAt = createdAt;
    }
    /** 같은 멱등성 키 재전송이 원래 요청과 같은 내용인지. 다르면 키 재사용 오류로 거부한다. */
    public boolean matches(Long fromAccountId, Long toAccountId, long amount) {
        return fromAccount.getId().equals(fromAccountId)
                && toAccount.getId().equals(toAccountId) && this.amount == amount;
    }
    public Long getId() { return id; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public Account getFromAccount() { return fromAccount; }
    public Account getToAccount() { return toAccount; }
    public long getAmount() { return amount; }
    public TransferStatus getStatus() { return status; }
    public long getFromBalanceAfter() { return fromBalanceAfter; }
    public long getToBalanceAfter() { return toBalanceAfter; }
    public LocalDate getBusinessDate() { return businessDate; }
    public LocalDate getTransferDate() { return transferDate; }
    public String getActor() { return actor; }
    public String getMemo() { return memo; }
    public Instant getCreatedAt() { return createdAt; }
}
