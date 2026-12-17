package com.banksettlement;
import com.banksettlement.application.*;
import com.banksettlement.domain.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

/**
 * RUNNING 복구 검증.
 * 실행 주체가 중간에 죽은 상황을 재현한다: 배치를 RUNNING으로 만들고 일부 계좌만 반영한 뒤
 * 하트비트를 과거로 돌려 "죽은 실행"으로 만든다. 재개해도 이미 반영된 계좌가
 * 중복 반영되지 않아야 한다.
 */
@SpringBootTest
class BatchRecoveryTest extends SettlementTestSupport {
    @Autowired BatchClaimer claimer;
    @Autowired AccountSettlementProcessor processor;
    @Autowired BatchRecoveryScheduler scheduler;
    @Autowired JdbcTemplate jdbc;

    private void makeHeartbeatStale(Long batchId) {
        jdbc.update("update settlement_batches set heartbeat_at = ? where id = ?",
                Timestamp.from(Instant.now().minus(1, ChronoUnit.HOURS)), batchId);
    }

    @Test @DisplayName("죽은 RUNNING 배치를 재개해도 이미 반영된 계좌는 중복 반영되지 않는다")
    void staleRunningBatchResumesWithoutDoubleApply() {
        List<Account> accounts = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Account account = open(100_000);
            collect("dep-" + i, account, TransactionType.DEPOSIT, 10_000);
            accounts.add(account);
        }
        SettlementBatch batch = settlementService.create("DEAD" + suffix, DAY, "tester");

        // 실행 시작 후 첫 계좌만 반영하고 죽은 상황 재현
        claimer.claim(batch.getId(), "tester");
        Long firstTxId = transactions.findByTransactionKey("dep-0" + suffix).orElseThrow().getId();
        processor.processStandaloneChunk(batch.getId(),
                Map.of(accounts.get(0).getId(), List.of(firstTxId)));
        assertThat(balanceOf(accounts.get(0))).isEqualTo(110_000);
        makeHeartbeatStale(batch.getId());

        SettlementBatch result = settlementService.execute(batch.getId(), "operator");

        assertThat(result.getStatus()).isEqualTo(SettlementStatus.COMPLETED);
        assertThat(result.getRecoveryCount()).isEqualTo(1);
        for (Account account : accounts)
            assertThat(balanceOf(account)).isEqualTo(110_000); // 첫 계좌가 두 번 반영되면 120,000
        assertThat(reconciliationService.reconcile(batch.getId()).balanced()).isTrue();
        assertThat(auditLogs.findAllByOrderByIdDesc())
                .anyMatch(a -> a.getAction().equals("SETTLEMENT_RECOVERED")
                        && a.getTargetId().equals("DEAD" + suffix));
    }

    @Test @DisplayName("하트비트가 살아 있는 RUNNING 배치는 복구할 수 없고, 끊기면 복구된다")
    void freshRunningBatchCannotBeRecovered() {
        Account account = open(100_000);
        collect("dep", account, TransactionType.DEPOSIT, 10_000);
        SettlementBatch batch = settlementService.create("ALIVE" + suffix, DAY, "tester");
        claimer.claim(batch.getId(), "tester"); // 하트비트 방금 갱신됨

        assertThatThrownBy(() -> settlementService.recover(batch.getId(), "operator"))
                .isInstanceOf(SettlementAlreadyRunningException.class);
        assertThat(balanceOf(account)).isEqualTo(100_000);

        makeHeartbeatStale(batch.getId());
        SettlementBatch result = settlementService.recover(batch.getId(), "operator");
        assertThat(result.getStatus()).isEqualTo(SettlementStatus.COMPLETED);
        assertThat(balanceOf(account)).isEqualTo(110_000);
    }

    @Test @DisplayName("복구 스케줄러가 죽은 배치를 찾아 자동 재개한다")
    void schedulerRecoversStaleBatch() {
        Account account = open(100_000);
        collect("dep", account, TransactionType.DEPOSIT, 10_000);
        SettlementBatch batch = settlementService.create("SCHED" + suffix, DAY, "tester");
        claimer.claim(batch.getId(), "tester");
        makeHeartbeatStale(batch.getId());

        assertThat(scheduler.scanAndRecover()).isEqualTo(1);
        assertThat(settlementService.get(batch.getId()).getStatus()).isEqualTo(SettlementStatus.COMPLETED);
        assertThat(balanceOf(account)).isEqualTo(110_000);
        // 이미 완료된 배치는 다시 건드리지 않는다
        assertThat(scheduler.scanAndRecover()).isZero();
    }

    @Test @DisplayName("부분 실패 상태로 죽은 배치를 재개하면 실패 계좌만 다시 시도한다")
    void stalePartialFailureResumes() {
        Account ok = open(100_000);
        Account short_ = open(10_000);
        collect("dep", ok, TransactionType.DEPOSIT, 10_000);
        collect("wd", short_, TransactionType.WITHDRAWAL, 50_000);
        SettlementBatch batch = settlementService.create("DEAD-PARTIAL" + suffix, DAY, "tester");

        claimer.claim(batch.getId(), "tester");
        Map<Long, List<Long>> chunk = new LinkedHashMap<>();
        chunk.put(ok.getId(), List.of(transactions.findByTransactionKey("dep" + suffix).orElseThrow().getId()));
        chunk.put(short_.getId(), List.of(transactions.findByTransactionKey("wd" + suffix).orElseThrow().getId()));
        processor.processStandaloneChunk(batch.getId(), chunk);
        makeHeartbeatStale(batch.getId());

        SettlementBatch result = settlementService.execute(batch.getId(), "operator");

        assertThat(result.getStatus()).isEqualTo(SettlementStatus.PARTIALLY_FAILED);
        assertThat(balanceOf(ok)).isEqualTo(110_000); // 중복 반영 없음
        assertThat(balanceOf(short_)).isEqualTo(10_000);
        assertThat(statusOf("wd")).isEqualTo(TransactionStatus.PENDING);
        // 실패 이력이 누적된다: 죽기 전 1회 + 재개 후 1회
        SettlementEntry failed = entryRepo.findByBatchIdAndAccountId(batch.getId(), short_.getId()).orElseThrow();
        assertThat(failed.getFailureCount()).isEqualTo(2);
        assertThat(reconciliationService.reconcile(batch.getId()).balanced()).isTrue();
    }
}
