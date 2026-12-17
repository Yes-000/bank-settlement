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
    @Column(nullable = false) private Instant createdAt = Instant.now();
    protected AuditLog() {}
    public AuditLog(String actor, String action, String targetType, String targetId, String detail) {
        this.actor = actor; this.action = action; this.targetType = targetType; this.targetId = targetId; this.detail = detail;
    }
    public Long getId() { return id; }
    public String getActor() { return actor; }
    public String getAction() { return action; }
    public String getTargetType() { return targetType; }
    public String getTargetId() { return targetId; }
    public String getDetail() { return detail; }
    public Instant getCreatedAt() { return createdAt; }
}
