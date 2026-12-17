package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;
@Service
public class SettlementService {
    private final SettlementBatchRepository batches; private final TransactionRepository transactions;
    private final SettlementEntryRepository entries; private final AuditLogRepository auditLogs;
    private final AccountSettlementProcessor processor; private final BatchClaimer claimer;
    public SettlementService(SettlementBatchRepository batches, TransactionRepository transactions,
                             SettlementEntryRepository entries, AuditLogRepository auditLogs,
                             AccountSettlementProcessor processor, BatchClaimer claimer) {
        this.batches = batches; this.transactions = transactions; this.entries = entries;
        this.auditLogs = auditLogs; this.processor = processor; this.claimer = claimer;
    }

    /** 정산 배치 생성. 같은 settlementKey면 기존 배치를 돌려준다(생성 멱등성). */
    @Transactional
    public SettlementBatch create(String settlementKey, LocalDate businessDate, String actor) {
        return batches.findBySettlementKey(settlementKey).orElseGet(() -> {
            SettlementBatch saved = batches.save(new SettlementBatch(settlementKey, businessDate));
            auditLogs.save(new AuditLog(actor, "SETTLEMENT_CREATED", "SETTLEMENT", settlementKey, "영업일 " + businessDate));
            return saved;
        });
    }

    /**
     * 정산 실행.
     * - 완료된 배치를 다시 실행하면 아무것도 바꾸지 않고 기존 결과를 돌려준다(실행 멱등성).
     * - 실행 중인 배치를 또 실행하면 409로 막는다(동시 실행 방지).
     * - 부분 실패 배치는 실패 계좌의 PENDING 거래만 다시 처리한다.
     */
    public SettlementBatch execute(Long batchId, String actor) {
        BatchClaimer.Claim claim = claimer.claim(batchId, actor);
        if (claim.alreadyCompleted()) return claim.batch();
        SettlementBatch batch = claim.batch();

        List<Transaction> pending = transactions
                .findByBusinessDateAndStatusOrderByAccountIdAscIdAsc(batch.getBusinessDate(), TransactionStatus.PENDING);
        Map<Long, List<Long>> byAccount = pending.stream().collect(Collectors.groupingBy(
                t -> t.getAccount().getId(), LinkedHashMap::new,
                Collectors.mapping(Transaction::getId, Collectors.toList())));

        int failedAccounts = 0;
        for (Map.Entry<Long, List<Long>> e : byAccount.entrySet()) {
            AccountSettlementProcessor.Result r = processor.process(batchId, e.getKey(), e.getValue());
            if (!r.success()) failedAccounts++;
        }
        return claimer.finish(batchId, failedAccounts, actor);
    }

    @Transactional(readOnly = true)
    public SettlementBatch get(Long id) {
        return batches.findById(id).orElseThrow(() -> new NotFoundException("정산 배치를 찾을 수 없습니다: " + id));
    }
    @Transactional(readOnly = true)
    public List<SettlementEntry> entriesOf(Long batchId) { return entries.findByBatchIdOrderByAccountIdAsc(batchId); }
}
