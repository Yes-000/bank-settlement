package com.banksettlement.domain;
import jakarta.persistence.*;
import java.time.Instant;
@Entity @Table(name = "audit_logs", indexes = @Index(name = "idx_audit_target", columnList = "target_type,target_id"))
public class AuditLog {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(nullable = false, length = 50) private String actor;
    @Column(nullable = false, length = 50) private String action;
    @Column(name = "target_type", nullable = false, length = 50) private String targetType;
    @Column(name = "target_id", nullable = false, length = 80) private String targetId;
    @Column(length = 1000) private String detail;
    @Column(nullable = false) private Instant createdAt;
    protected AuditLog() {}
    /** 시각은 호출 쪽이 주입받은 Clock으로 만든다(테스트에서 고정 가능하게). */
    public AuditLog(String actor, String action, String targetType, String targetId, String detail,
                    Instant createdAt) {
        this.actor = actor; this.action = action; this.targetType = targetType; this.targetId = targetId;
        this.detail = detail; this.createdAt = createdAt;
    }
    /**
     * 하위호환용. 새 호출부는 Clock을 주입받아 위 생성자를 쓴다.
     * 기존 호출부(AccountService/TransactionService/TransferExecutor)가 옮겨가면 제거한다.
     */
    public AuditLog(String actor, String action, String targetType, String targetId, String detail) {
        this(actor, action, targetType, targetId, detail, Instant.now());
    }
    public Long getId() { return id; }
    public String getActor() { return actor; }
    public String getAction() { return action; }
    public String getTargetType() { return targetType; }
    public String getTargetId() { return targetId; }
    public String getDetail() { return detail; }
    public Instant getCreatedAt() { return createdAt; }
}
