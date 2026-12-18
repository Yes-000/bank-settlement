package com.banksettlement.application;
import com.banksettlement.config.SettlementProperties;
import com.banksettlement.domain.SettlementBatch;
import com.banksettlement.domain.SettlementStatus;
import com.banksettlement.infrastructure.SettlementBatchRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * 죽은 RUNNING 배치를 주기적으로 찾아 자동 재개한다.
 * 실행 주체가 죽으면 하트비트가 끊기고, 타임아웃이 지나면 이 스캔이 이어받는다.
 * 수동 복구(POST /api/settlements/{id}/recover)와 같은 경로를 타므로 동작이 갈리지 않는다.
 */
@Component
public class BatchRecoveryScheduler {
    private static final Logger log = LoggerFactory.getLogger(BatchRecoveryScheduler.class);
    private final SettlementBatchRepository batches;
    private final SettlementService settlementService;
    private final Clock clock;
    private final SettlementProperties properties;

    public BatchRecoveryScheduler(SettlementBatchRepository batches, SettlementService settlementService,
                                  Clock clock, SettlementProperties properties) {
        this.batches = batches; this.settlementService = settlementService;
        this.clock = clock; this.properties = properties;
    }

    @Scheduled(scheduler = "recoveryScheduler", fixedDelayString = "${settlement.recovery.scheduler-delay:60s}",
            initialDelayString = "${settlement.recovery.scheduler-delay:60s}")
    public void scheduledScan() {
        if (!properties.recovery().schedulerEnabled()) return;
        scanAndRecover();
    }

    /** 하트비트가 끊긴 RUNNING 배치를 모두 재개한다. 재개한 배치 수를 돌려준다. */
    public int scanAndRecover() {
        Instant threshold = clock.instant().minus(properties.recovery().heartbeatTimeout());
        List<SettlementBatch> stale = batches.findStaleRunning(SettlementStatus.RUNNING, threshold);
        int recovered = 0;
        for (SettlementBatch batch : stale) {
            try {
                settlementService.recover(batch.getId(), "recovery-scheduler");
                recovered++;
                log.info("죽은 정산 배치를 복구했습니다: {} (복구 {}회째)",
                        batch.getSettlementKey(), batch.getRecoveryCount() + 1);
            } catch (SettlementAlreadyRunningException e) {
                // 스캔과 실제 실행이 경합한 경우. 살아 있는 실행이므로 건드리지 않는다.
                log.debug("복구 스캔 중 실행 재개가 감지돼 건너뜁니다: {}", batch.getSettlementKey());
            } catch (RuntimeException e) {
                // 한 배치 복구 실패가 다른 배치 복구를 막지 않게 한다. 다음 스캔에서 다시 시도된다.
                log.warn("정산 배치 복구에 실패했습니다: {}", batch.getSettlementKey(), e);
            }
        }
        return recovered;
    }
}
