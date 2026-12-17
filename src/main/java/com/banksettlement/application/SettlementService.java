package com.banksettlement.application;
import com.banksettlement.config.SettlementProperties;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
@Service
public class SettlementService {
    private final SettlementBatchRepository batches; private final TransactionRepository transactions;
    private final SettlementEntryRepository entries; private final ReversalEntryRepository reversals;
    private final AuditLogRepository auditLogs;
    private final AccountSettlementProcessor processor; private final BatchClaimer claimer;
    private final ReversalService reversalService;
    private final BusinessCalendar calendar; private final SettlementProperties properties;
    public SettlementService(SettlementBatchRepository batches, TransactionRepository transactions,
                             SettlementEntryRepository entries, ReversalEntryRepository reversals,
                             AuditLogRepository auditLogs,
                             AccountSettlementProcessor processor, BatchClaimer claimer,
                             ReversalService reversalService,
                             BusinessCalendar calendar, SettlementProperties properties) {
        this.batches = batches; this.transactions = transactions; this.entries = entries;
        this.reversals = reversals; this.auditLogs = auditLogs;
        this.processor = processor; this.claimer = claimer; this.reversalService = reversalService;
        this.calendar = calendar; this.properties = properties;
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
                               : " (요청일 " + businessDate + "가 영업일이 아니어서 이월)")));
            return saved;
        });
    }

    /**
     * 정산 실행.
     * - 완료된 배치를 다시 실행하면 아무것도 바꾸지 않고 기존 결과를 돌려준다(실행 멱등성).
     * - 실행 중인 배치를 또 실행하면 409로 막는다. 단, 하트비트가 끊긴 죽은 실행은 이어받아 재개한다.
     * - 부분 실패 배치는 PENDING으로 남은 거래만 다시 처리한다.
     *
     * PENDING 거래는 전체 엔티티를 올리지 않고 커서(id) 기반 페이지로 id/계좌/이체 키만 읽어
     * 처리 단위를 구성한다. 단독 거래 청크는 계좌 집합이 서로 겹치지 않으므로 병렬로 처리하고,
     * 이체 단위는 같은 계좌를 공유할 수 있어 순차로 처리한다.
     * 처리 순서는 단독 거래 먼저, 이체 나중이다. 같은 영업일 입금이 먼저 반영돼야
     * 그 돈으로 나가는 이체가 잔액 부족으로 보류되지 않기 때문이다.
     */
    public SettlementBatch execute(Long batchId, String actor) {
        BatchClaimer.Claim claim = claimer.claim(batchId, actor);
        if (claim.alreadyCompleted()) return claim.batch();
        SettlementBatch batch = claim.batch();

        PendingUnits units = collectPendingUnits(batch.getBusinessDate());
        Heartbeat heartbeat = new Heartbeat(batchId);
        Set<Long> failedAccountIds = new LinkedHashSet<>();
        failedAccountIds.addAll(processStandaloneChunks(batchId, units.standaloneByAccount(), heartbeat));
        for (List<Long> unit : units.transferUnits()) {
            failedAccountIds.addAll(processor.process(batchId, unit).failedAccountIds());
            heartbeat.maybeTouch();
        }
        return claimer.finish(batchId, failedAccountIds, actor);
    }

    /**
     * 죽은 RUNNING 배치 복구 진입점. 하트비트가 살아 있으면 409로 거부되고,
     * 끊겼으면 execute와 같은 경로로 이어받아 재개한다.
     */
    public SettlementBatch recover(Long batchId, String actor) {
        return execute(batchId, actor);
    }

    private record PendingUnits(Map<Long, List<Long>> standaloneByAccount, List<List<Long>> transferUnits) {}

    /** PENDING 거래를 커서 페이지로 읽어 처리 단위(계좌별 단독 거래, 이체 쌍)로 구성한다. */
    private PendingUnits collectPendingUnits(LocalDate businessDate) {
        Map<Long, List<Long>> standaloneByAccount = new LinkedHashMap<>();
        Map<String, List<Long>> transferById = new TreeMap<>();
        int pageSize = properties.execution().pageSize();
        long afterId = 0L;
        while (true) {
            List<TransactionRepository.PendingTransactionView> page = transactions.findPendingAfter(
                    businessDate, TransactionStatus.PENDING, afterId, PageRequest.of(0, pageSize));
            if (page.isEmpty()) break;
            for (TransactionRepository.PendingTransactionView tx : page) {
                if (tx.getTransferId() == null)
                    standaloneByAccount.computeIfAbsent(tx.getAccountId(), k -> new ArrayList<>()).add(tx.getId());
                else
                    transferById.computeIfAbsent(tx.getTransferId(), k -> new ArrayList<>()).add(tx.getId());
                afterId = tx.getId();
            }
            if (page.size() < pageSize) break;
        }
        return new PendingUnits(standaloneByAccount, new ArrayList<>(transferById.values()));
    }

    /**
     * 단독 거래 청크들을 병렬로 처리한다.
     * 청크끼리 계좌가 겹치지 않고 각 청크 안에서는 계좌 id 오름차순으로 잠그므로 교착이 없다.
     * 한 청크가 DB 오류로 실패하면 배치는 RUNNING으로 남아 하트비트 복구 대상이 된다.
     * 이미 커밋된 청크는 SETTLED 상태라 재개 시 다시 반영되지 않는다.
     */
    private Set<Long> processStandaloneChunks(Long batchId, Map<Long, List<Long>> standaloneByAccount,
                                              Heartbeat heartbeat) {
        List<Map<Long, List<Long>>> chunks = new ArrayList<>();
        List<Map.Entry<Long, List<Long>>> accounts = new ArrayList<>(standaloneByAccount.entrySet());
        int chunkSize = properties.execution().chunkSize();
        for (int from = 0; from < accounts.size(); from += chunkSize) {
            Map<Long, List<Long>> chunk = new LinkedHashMap<>();
            accounts.subList(from, Math.min(from + chunkSize, accounts.size()))
                    .forEach(e -> chunk.put(e.getKey(), e.getValue()));
            chunks.add(chunk);
        }
        Set<Long> failedAccountIds = new LinkedHashSet<>();
        int parallelism = Math.min(properties.execution().parallelism(), Math.max(1, chunks.size()));
        if (parallelism == 1) {
            for (Map<Long, List<Long>> chunk : chunks) {
                failedAccountIds.addAll(processor.processStandaloneChunk(batchId, chunk).failedAccountIds());
                heartbeat.maybeTouch();
            }
            return failedAccountIds;
        }
        ExecutorService pool = Executors.newFixedThreadPool(parallelism, runnable -> {
            Thread thread = new Thread(runnable, "settlement-chunk-worker");
            thread.setDaemon(true);
            return thread;
        });
        try {
            List<Future<AccountSettlementProcessor.Result>> futures = chunks.stream()
                    .map(chunk -> pool.submit(() -> processor.processStandaloneChunk(batchId, chunk)))
                    .toList();
            for (Future<AccountSettlementProcessor.Result> future : futures) {
                failedAccountIds.addAll(future.get().failedAccountIds());
                heartbeat.maybeTouch();
            }
            return failedAccountIds;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("정산 실행이 중단됐습니다. 배치는 RUNNING으로 남아 복구 대상입니다.", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(
                    "정산 청크 처리 중 오류가 발생했습니다. 배치는 RUNNING으로 남아 하트비트 복구로 재개할 수 있습니다.",
                    e.getCause());
        } finally {
            pool.shutdownNow();
        }
    }

    /** 하트비트 갱신을 최소 간격으로 제한한다. 청크마다 DB를 치면 그 자체가 병목이 된다. */
    private class Heartbeat {
        private final Long batchId;
        private long lastTouchedNanos = System.nanoTime();
        Heartbeat(Long batchId) { this.batchId = batchId; }
        void maybeTouch() {
            long now = System.nanoTime();
            if (now - lastTouchedNanos >= properties.execution().heartbeatInterval().toNanos()) {
                claimer.heartbeat(batchId);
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
    public java.util.Optional<SettlementBatch> latest() { return batches.findTopByOrderByIdDesc(); }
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
