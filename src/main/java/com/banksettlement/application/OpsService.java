package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.lang.management.ManagementFactory;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 헬스체크/메트릭.
 * Actuator 의존성을 추가하는 대신 필요한 것만 단순하게 제공한다.
 * 운영에서 봐야 하는 것: DB가 닿는가, 미정산/실패가 쌓이고 있는가, 복구가 몇 번 일어났는가.
 */
@Service
public class OpsService {
    private final AccountRepository accounts;
    private final TransactionRepository transactions;
    private final SettlementBatchRepository batches;
    private final SettlementEntryRepository entries;
    private final AuditLogRepository auditLogs;
    private final Clock clock;

    public OpsService(AccountRepository accounts, TransactionRepository transactions,
                      SettlementBatchRepository batches, SettlementEntryRepository entries,
                      AuditLogRepository auditLogs, Clock clock) {
        this.accounts = accounts; this.transactions = transactions; this.batches = batches;
        this.entries = entries; this.auditLogs = auditLogs; this.clock = clock;
    }

    public record Health(String status, boolean databaseReachable, long uptimeMillis, Instant checkedAt) {}

    public record Metrics(long accountCount, long pendingTransactionCount, long settledTransactionCount,
                          Map<String, Long> batchesByStatus, long failedEntryCount,
                          long totalRecoveryCount, long auditLogCount) {}

    @Transactional(readOnly = true)
    public Health health() {
        boolean databaseReachable;
        try {
            batches.count();
            databaseReachable = true;
        } catch (RuntimeException e) {
            databaseReachable = false;
        }
        return new Health(databaseReachable ? "UP" : "DOWN", databaseReachable,
                ManagementFactory.getRuntimeMXBean().getUptime(), clock.instant());
    }

    @Transactional(readOnly = true)
    public Metrics metrics() {
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (SettlementStatus status : SettlementStatus.values())
            byStatus.put(status.name(), batches.countByStatus(status));
        return new Metrics(
                accounts.count(),
                transactions.countByStatus(TransactionStatus.PENDING),
                transactions.countByStatus(TransactionStatus.SETTLED),
                byStatus,
                entries.countByStatus(EntryStatus.FAILED),
                batches.sumRecoveryCount(),
                auditLogs.count());
    }

    /** 감사 로그 최신순 페이지 조회. 컨트롤러가 리포지토리를 직접 부르지 않게 서비스로 내렸다. */
    @Transactional(readOnly = true)
    public List<AuditLog> auditLogs(int page, int size) {
        int pageSize = Math.min(Math.max(size, 1), 100);
        return auditLogs.findAll(PageRequest.of(Math.max(page, 0), pageSize,
                Sort.by(Sort.Direction.DESC, "id"))).getContent();
    }
}
