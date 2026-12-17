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
    /** 단독 거래 청크 크기(계좌 수). 클수록 커밋 횟수가 줄지만 DB 오류 시 롤백 범위가 커진다. */
    static final int STANDALONE_CHUNK_SIZE = 100;

    private final SettlementBatchRepository batches; private final TransactionRepository transactions;
    private final SettlementEntryRepository entries; private final ReversalEntryRepository reversals;
    private final AuditLogRepository auditLogs;
    private final AccountSettlementProcessor processor; private final BatchClaimer claimer;
    private final ReversalService reversalService;
    public SettlementService(SettlementBatchRepository batches, TransactionRepository transactions,
                             SettlementEntryRepository entries, ReversalEntryRepository reversals,
                             AuditLogRepository auditLogs,
                             AccountSettlementProcessor processor, BatchClaimer claimer,
                             ReversalService reversalService) {
        this.batches = batches; this.transactions = transactions; this.entries = entries;
        this.reversals = reversals; this.auditLogs = auditLogs;
        this.processor = processor; this.claimer = claimer; this.reversalService = reversalService;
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
     * - 실행 중인 배치를 또 실행하면 409로 막는다(동시 실행 방지). 역분개된 배치는 실행 거부.
     * - 부분 실패 배치는 PENDING으로 남은 거래만 다시 처리한다.
     *
     * 처리 순서: 단독 거래 단위(계좌별)를 먼저, 이체 단위(transferId 쌍)를 나중에 처리한다.
     * 같은 영업일 입금이 먼저 반영돼야 그 돈으로 나가는 이체가 잔액 부족으로 보류되지 않기 때문이다.
     * 이체 쌍은 한 단위로 묶여 둘 다 반영되거나 둘 다 보류된다.
     */
    public SettlementBatch execute(Long batchId, String actor) {
        BatchClaimer.Claim claim = claimer.claim(batchId, actor);
        if (claim.alreadyCompleted()) return claim.batch();
        SettlementBatch batch = claim.batch();

        List<Transaction> pending = transactions
                .findByBusinessDateAndStatusOrderByAccountIdAscIdAsc(batch.getBusinessDate(), TransactionStatus.PENDING);

        Map<Long, List<Long>> standaloneByAccount = pending.stream()
                .filter(t -> !t.isTransferLeg())
                .collect(Collectors.groupingBy(t -> t.getAccount().getId(), LinkedHashMap::new,
                        Collectors.mapping(Transaction::getId, Collectors.toList())));
        Map<String, List<Long>> transferById = pending.stream()
                .filter(Transaction::isTransferLeg)
                .collect(Collectors.groupingBy(Transaction::getTransferId, TreeMap::new,
                        Collectors.mapping(Transaction::getId, Collectors.toList())));

        Set<Long> failedAccountIds = new LinkedHashSet<>();
        List<Map.Entry<Long, List<Long>>> standalone = new ArrayList<>(standaloneByAccount.entrySet());
        for (int from = 0; from < standalone.size(); from += STANDALONE_CHUNK_SIZE) {
            Map<Long, List<Long>> chunk = new LinkedHashMap<>();
            standalone.subList(from, Math.min(from + STANDALONE_CHUNK_SIZE, standalone.size()))
                    .forEach(e -> chunk.put(e.getKey(), e.getValue()));
            failedAccountIds.addAll(processor.processStandaloneChunk(batchId, chunk).failedAccountIds());
        }
        for (List<Long> unit : transferById.values())
            failedAccountIds.addAll(processor.process(batchId, unit).failedAccountIds());
        return claimer.finish(batchId, failedAccountIds, actor);
    }

    /**
     * 역분개(정산 취소). 원래 기록을 지우지 않고 반대 분개로 잔액을 원복한다.
     * 이미 역분개된 배치를 다시 취소하면 아무것도 바꾸지 않고 기존 결과를 돌려준다(멱등성).
     */
    public SettlementBatch reverse(Long batchId, String actor, String reason) {
        return reversalService.reverse(batchId, actor, reason);
    }

    @Transactional(readOnly = true)
    public SettlementBatch get(Long id) {
        return batches.findById(id).orElseThrow(() -> new NotFoundException("정산 배치를 찾을 수 없습니다: " + id));
    }
    @Transactional(readOnly = true)
    public List<SettlementEntry> entriesOf(Long batchId) { return entries.findByBatchIdOrderByAccountIdAsc(batchId); }
    @Transactional(readOnly = true)
    public List<ReversalEntry> reversalEntriesOf(Long batchId) {
        return reversals.findByBatchIdOrderByAccountIdAsc(batchId);
    }
}
