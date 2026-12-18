package com.banksettlement.application;
import com.banksettlement.config.SettlementProperties;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Clock;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
@Service
public class SettlementService {
    private static final List<TransactionType> TRANSFER_TYPES =
            List.of(TransactionType.TRANSFER_IN, TransactionType.TRANSFER_OUT);
    private final SettlementBatchRepository batches; private final TransactionRepository transactions;
    private final SettlementEntryRepository entries; private final ReversalEntryRepository reversals;
    private final AuditLogRepository auditLogs;
    private final AccountSettlementProcessor processor; private final BatchClaimer claimer;
    private final ReversalService reversalService;
    private final BusinessCalendar calendar; private final SettlementProperties properties;
    private final Clock clock;
    public SettlementService(SettlementBatchRepository batches, TransactionRepository transactions,
                             SettlementEntryRepository entries, ReversalEntryRepository reversals,
                             AuditLogRepository auditLogs,
                             AccountSettlementProcessor processor, BatchClaimer claimer,
                             ReversalService reversalService,
                             BusinessCalendar calendar, SettlementProperties properties, Clock clock) {
        this.batches = batches; this.transactions = transactions; this.entries = entries;
        this.reversals = reversals; this.auditLogs = auditLogs;
        this.processor = processor; this.claimer = claimer; this.reversalService = reversalService;
        this.calendar = calendar; this.properties = properties; this.clock = clock;
    }

    /**
     * 정산 배치 생성. 같은 settlementKey면 기존 배치를 돌려준다(생성 멱등성).
     * 영업일이 아닌 날짜로 만들면 다음 영업일로 이월한다(거래 수집과 같은 규칙).
     */
    @Transactional
    public SettlementBatch create(String settlementKey, LocalDate businessDate, String actor) {
        return batches.findBySettlementKey(settlementKey).orElseGet(() -> {
            LocalDate effectiveDate = calendar.rollForward(businessDate);
            SettlementBatch saved = batches.save(new SettlementBatch(settlementKey, effectiveDate));
            auditLogs.save(new AuditLog(actor, "SETTLEMENT_CREATED", "SETTLEMENT", settlementKey,
                    "영업일 " + effectiveDate
                            + (effectiveDate.equals(businessDate) ? ""
                               : " (요청일 " + businessDate + "가 영업일이 아니어서 이월)"),
                    clock.instant()));
            return saved;
        });
    }

    /**
     * 정산 실행.
     * - 완료된 배치를 다시 실행하면 미정산 거래가 없을 때만 기존 결과를 돌려준다(실행 멱등성).
     *   완료 후 같은 영업일로 들어온 거래가 있으면 배치를 다시 열어 추가 정산한다.
     * - 실행 중인 배치를 또 실행하면 409로 막는다. 단, 하트비트가 끊긴 죽은 실행은 이어받아 재개한다.
     * - 부분 실패 배치는 PENDING으로 남은 거래만 다시 처리한다.
     *
     * PENDING 거래는 전체 id를 메모리에 누적하지 않고 커서 페이지로 흘려보내며 처리한다.
     * 단독 거래는 (계좌, id) 순으로 읽어 계좌 단위 청크를 만들고, 청크끼리 계좌가 겹치지
     * 않으므로 병렬로 처리한다(동시에 떠 있는 청크 수에도 상한을 둔다).
     * 이체 쌍은 (transferId, id) 순으로 읽어 쌍 단위로 순차 처리한다.
     * transferId 없는 이체 거래는 한쪽만 반영하지 않고 건별 보류 사유를 기록한다.
     * 처리 순서는 단독 거래 먼저, 이체 나중이다. 같은 영업일 입금이 먼저 반영돼야
     * 그 돈으로 나가는 이체가 잔액 부족으로 보류되지 않기 때문이다.
     * 청크 하나의 거래 수는 IN 목록 상한(1000건)을 넘지 않는다.
     */
    public SettlementBatch execute(Long batchId, String actor) {
        BatchClaimer.Claim claim = claimer.claim(batchId, actor);
        if (claim.alreadyCompleted()) return claim.batch();
        SettlementBatch batch = claim.batch();
        Heartbeat heartbeat = new Heartbeat(batchId, claim.executionToken());
        Set<Long> failedAccountIds = new LinkedHashSet<>();
        failedAccountIds.addAll(streamStandalone(batchId, batch.getBusinessDate(), heartbeat));
        failedAccountIds.addAll(streamTransfers(batchId, batch.getBusinessDate(), heartbeat));
        failedAccountIds.addAll(streamOrphanTransfers(batchId, batch.getBusinessDate(), heartbeat));
        return claimer.finish(batchId, claim.executionToken(), failedAccountIds, actor);
    }

    /**
     * 죽은 RUNNING 배치 복구 진입점. 하트비트가 살아 있으면 409로 거부되고,
     * 끊겼으면 execute와 같은 경로로 이어받아 재개한다.
     */
    public SettlementBatch recover(Long batchId, String actor) {
        return execute(batchId, actor);
    }

    /** 단독 거래를 (계좌, id) 커서로 흘려보내며 계좌 청크를 병렬 처리한다. */
    private Set<Long> streamStandalone(Long batchId, LocalDate businessDate, Heartbeat heartbeat) {
        int pageSize = properties.execution().pageSize();
        int chunkSize = properties.execution().chunkSize();
        try (ChunkRunner runner = new ChunkRunner(batchId, heartbeat)) {
            Map<Long, List<Long>> chunk = new LinkedHashMap<>();
            int chunkTxCount = 0;
            Long currentAccountId = null;
            List<Long> currentIds = new ArrayList<>();
            long afterAccountId = 0L;
            long afterId = 0L;
            while (true) {
                List<TransactionRepository.PendingTransactionView> page =
                        transactions.findStandalonePendingAfter(businessDate, TransactionStatus.PENDING,
                                TRANSFER_TYPES, afterAccountId, afterId, PageRequest.of(0, pageSize));
                if (page.isEmpty()) break;
                for (TransactionRepository.PendingTransactionView tx : page) {
                    afterAccountId = tx.getAccountId();
                    afterId = tx.getId();
                    if (currentAccountId == null || !currentAccountId.equals(tx.getAccountId())) {
                        // 계좌가 바뀌었다: 모아 둔 이전 계좌를 청크에 넣는다.
                        if (currentAccountId != null && !currentIds.isEmpty()) {
                            if (!chunk.isEmpty() && (chunk.size() >= chunkSize
                                    || chunkTxCount + currentIds.size() > AccountSettlementProcessor.IN_LIMIT)) {
                                runner.submit(chunk);
                                chunk = new LinkedHashMap<>();
                                chunkTxCount = 0;
                            }
                            chunk.put(currentAccountId, currentIds);
                            chunkTxCount += currentIds.size();
                            if (chunk.size() >= chunkSize
                                    || chunkTxCount >= AccountSettlementProcessor.IN_LIMIT) {
                                runner.submit(chunk);
                                chunk = new LinkedHashMap<>();
                                chunkTxCount = 0;
                            }
                        }
                        currentAccountId = tx.getAccountId();
                        currentIds = new ArrayList<>();
                    }
                    currentIds.add(tx.getId());
                    if (currentIds.size() >= AccountSettlementProcessor.IN_LIMIT) {
                        // 한 계좌 거래가 상한을 넘으면 조각내되, 같은 계좌 조각끼리는
                        // entry 경합이 없게 완료를 기다린 뒤 다음 조각을 읽는다.
                        runner.submitAndWait(Map.of(currentAccountId, currentIds));
                        currentIds = new ArrayList<>();
                    }
                }
                heartbeat.maybeTouch();
                if (page.size() < pageSize) break;
            }
            if (currentAccountId != null && !currentIds.isEmpty()) {
                if (!chunk.isEmpty() && (chunk.size() >= chunkSize
                        || chunkTxCount + currentIds.size() > AccountSettlementProcessor.IN_LIMIT)) {
                    runner.submit(chunk);
                    chunk = new LinkedHashMap<>();
                }
                chunk.put(currentAccountId, currentIds);
            }
            if (!chunk.isEmpty()) runner.submit(chunk);
            runner.drainAll();
            return runner.failedAccountIds();
        }
    }

    /** 이체 쌍을 (transferId, id) 커서로 흘려보내며 쌍 단위로 순차 처리한다. */
    private Set<Long> streamTransfers(Long batchId, LocalDate businessDate, Heartbeat heartbeat) {
        int pageSize = properties.execution().pageSize();
        Set<Long> failedAccountIds = new LinkedHashSet<>();
        String currentTransferId = null;
        List<Long> currentIds = new ArrayList<>();
        String afterTransferId = null;
        long afterId = 0L;
        while (true) {
            List<TransactionRepository.PendingTransactionView> page =
                    transactions.findTransferPendingAfter(businessDate, TransactionStatus.PENDING,
                            afterTransferId, afterId, PageRequest.of(0, pageSize));
            if (page.isEmpty()) break;
            for (TransactionRepository.PendingTransactionView tx : page) {
                afterTransferId = tx.getTransferId();
                afterId = tx.getId();
                if (currentTransferId == null || !currentTransferId.equals(tx.getTransferId())) {
                    if (!currentIds.isEmpty()) {
                        failedAccountIds.addAll(processor.process(batchId, currentIds).failedAccountIds());
                        heartbeat.maybeTouch();
                    }
                    currentTransferId = tx.getTransferId();
                    currentIds = new ArrayList<>();
                }
                currentIds.add(tx.getId());
                if (currentIds.size() >= AccountSettlementProcessor.IN_LIMIT) {
                    // 같은 transferId가 비정상적으로 많으면 상한에서 끊어 처리한다(쌍 검증에서 보류된다).
                    failedAccountIds.addAll(processor.process(batchId, currentIds).failedAccountIds());
                    heartbeat.maybeTouch();
                    currentIds = new ArrayList<>();
                }
            }
            heartbeat.maybeTouch();
            if (page.size() < pageSize) break;
        }
        if (!currentIds.isEmpty())
            failedAccountIds.addAll(processor.process(batchId, currentIds).failedAccountIds());
        return failedAccountIds;
    }

    /** transferId 없는 이체 거래를 건별로 보류 처리한다(실패 사유가 entry에 남는다). */
    private Set<Long> streamOrphanTransfers(Long batchId, LocalDate businessDate, Heartbeat heartbeat) {
        int pageSize = properties.execution().pageSize();
        Set<Long> failedAccountIds = new LinkedHashSet<>();
        long afterId = 0L;
        while (true) {
            List<TransactionRepository.PendingTransactionView> page =
                    transactions.findOrphanTransferPendingAfter(businessDate, TransactionStatus.PENDING,
                            TRANSFER_TYPES, afterId, PageRequest.of(0, pageSize));
            if (page.isEmpty()) break;
            for (TransactionRepository.PendingTransactionView tx : page) {
                afterId = tx.getId();
                failedAccountIds.addAll(processor.process(batchId, List.of(tx.getId())).failedAccountIds());
                heartbeat.maybeTouch();
            }
            if (page.size() < pageSize) break;
        }
        return failedAccountIds;
    }

    /**
     * 단독 거래 청크 병렬 실행기. 청크끼리 계좌가 겹치지 않고 각 청크 안에서는
     * 계좌 id 오름차순으로 잠그므로 교착이 없다. 동시에 떠 있는 청크 수를 제한해
     * 전체 청크를 메모리에 쌓지 않는다.
     * 한 청크가 DB 오류로 실패하면 배치는 RUNNING으로 남아 하트비트 복구 대상이 된다.
     * 이미 커밋된 청크는 SETTLED 상태라 재개 시 다시 반영되지 않는다.
     */
    private class ChunkRunner implements AutoCloseable {
        private final Long batchId;
        private final Heartbeat heartbeat;
        private final int parallelism = properties.execution().parallelism();
        private final ExecutorService pool;
        private final Deque<Future<AccountSettlementProcessor.Result>> inFlight = new ArrayDeque<>();
        private final Set<Long> failedAccountIds = new LinkedHashSet<>();

        ChunkRunner(Long batchId, Heartbeat heartbeat) {
            this.batchId = batchId;
            this.heartbeat = heartbeat;
            this.pool = parallelism == 1 ? null
                    : Executors.newFixedThreadPool(parallelism, runnable -> {
                        Thread thread = new Thread(runnable, "settlement-chunk-worker");
                        thread.setDaemon(true);
                        return thread;
                    });
        }

        void submit(Map<Long, List<Long>> chunk) {
            if (pool == null) {
                failedAccountIds.addAll(processor.processStandaloneChunk(batchId, chunk).failedAccountIds());
                heartbeat.maybeTouch();
                return;
            }
            inFlight.addLast(pool.submit(() -> processor.processStandaloneChunk(batchId, chunk)));
            if (inFlight.size() >= parallelism * 2) drainOldest();
            heartbeat.maybeTouch();
        }

        /** 같은 계좌의 다음 조각을 읽기 전에 이 조각의 완료를 기다린다. */
        void submitAndWait(Map<Long, List<Long>> chunk) {
            submit(chunk);
            drainAll();
        }

        void drainAll() {
            while (!inFlight.isEmpty()) drainOldest();
        }

        private void drainOldest() {
            Future<AccountSettlementProcessor.Result> future = inFlight.pollFirst();
            if (future == null) return;
            try {
                failedAccountIds.addAll(future.get().failedAccountIds());
                heartbeat.maybeTouch();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("정산 실행이 중단됐습니다. 배치는 RUNNING으로 남아 복구 대상입니다.", e);
            } catch (ExecutionException e) {
                throw new IllegalStateException(
                        "정산 청크 처리 중 오류가 발생했습니다. 배치는 RUNNING으로 남아 하트비트 복구로 재개할 수 있습니다.",
                        e.getCause());
            }
        }

        Set<Long> failedAccountIds() { return failedAccountIds; }

        @Override public void close() {
            if (pool != null) pool.shutdownNow();
        }
    }

    /** 하트비트 갱신을 최소 간격으로 제한한다. 청크마다 DB를 치면 그 자체가 병목이 된다. */
    private class Heartbeat {
        private final Long batchId;
        private final String executionToken;
        private long lastTouchedNanos = System.nanoTime();
        Heartbeat(Long batchId, String executionToken) {
            this.batchId = batchId;
            this.executionToken = executionToken;
        }
        void maybeTouch() {
            long now = System.nanoTime();
            if (now - lastTouchedNanos >= properties.execution().heartbeatInterval().toNanos()) {
                claimer.heartbeat(batchId, executionToken);
                lastTouchedNanos = now;
            }
        }
    }

    /**
     * 역분개(정산 취소). 원래 기록을 지우지 않고 반대 분개로 잔액을 원복한다.
     * 이미 역분개된 배치를 다시 취소하면 아무것도 바꾸지 않고 기존 결과를 돌려준다(멱등성).
     */
    public SettlementBatch reverse(Long batchId, String actor, String reason) {
        return reversalService.reverse(batchId, actor, reason);
    }

    @Transactional(readOnly = true)
    public Optional<SettlementBatch> latest() { return batches.findTopByOrderByIdDesc(); }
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
