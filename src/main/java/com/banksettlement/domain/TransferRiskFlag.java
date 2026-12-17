package com.banksettlement.domain;
import jakarta.persistence.*;
import java.time.Instant;

/**
 * 이상거래 플래그. 이체를 막지 않고 기록만 남긴다.
 * 오탐으로 정상 고객의 돈을 막는 것보다, 기록을 남기고 사후에 판단하는 쪽이
 * 제품 레이어의 기본값이라고 본다.
 */
@Entity @Table(name = "transfer_risk_flags",
    indexes = @Index(name = "idx_risk_account_created", columnList = "account_id,created_at"))
public class TransferRiskFlag {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "transfer_id", nullable = false) private Transfer transfer;
    /** 플래그 대상 계좌(보내는 계좌). */
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "account_id", nullable = false) private Account account;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 30) private RiskRule rule;
    @Column(nullable = false, length = 500) private String detail;
    @Column(nullable = false) private Instant createdAt;
    protected TransferRiskFlag() {}
    public TransferRiskFlag(Transfer transfer, Account account, RiskRule rule, String detail, Instant createdAt) {
        this.transfer = transfer; this.account = account; this.rule = rule;
        this.detail = detail; this.createdAt = createdAt;
    }
    public Long getId() { return id; }
    public Transfer getTransfer() { return transfer; }
    public Account getAccount() { return account; }
    public RiskRule getRule() { return rule; }
    public String getDetail() { return detail; }
    public Instant getCreatedAt() { return createdAt; }
}
