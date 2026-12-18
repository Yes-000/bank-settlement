package com.banksettlement;
import com.banksettlement.application.*;
import com.banksettlement.domain.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import java.sql.Timestamp;
import java.time.*;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;

/**
 * ECC 감사(2026-12-18) 정산 코어 지적 수정 검증.
 * C1 동시 배치 이중 반영은 SettlementConcurrencyTest가, 나머지는 여기서 검증한다.
 */
@SpringBootTest
class EccCoreFixTest extends SettlementTestSupport {
    @Autowired BatchClaimer claimer;
    @Autowired JdbcTemplate jdbc;

    @Test @DisplayName("C2: stale 실행의 finish/heartbeat는 역분개된 배치를 되살리지 못한다")
    void staleFinishCannotResurrectReversedBatch() {
        Account account = open(100_000);
        collect("dep", account, TransactionType.DEPOSIT, 10_000);
        SettlementBatch batch = settlementService.create("FENCING" + suffix, DAY, "tester");

        // 실행 A가 claim한 뒤 하트비트가 끊긴 상황 재현
        BatchClaimer.Claim staleClaim = claimer.claim(batch.getId(), "tester");
        jdbc.update("update settlement_batches set heartbeat_at = ? where id = ?",
                Timestamp.from(Instant.now().minus(Duration.ofHours(1))), batch.getId());

        // 실행 B가 이어받아 완료하고, 운영자가 역분개한다
        SettlementBatch completed = settlementService.execute(batch.getId(), "operator");
        assertThat(completed.getStatus()).isEqualTo(SettlementStatus.COMPLETED);
        settlementService.reverse(batch.getId(), "operator", "잘못된 정산");
        assertThat(balanceOf(account)).isEqualTo(100_000);
        Instant heartbeatBefore = settlementService.get(batch.getId()).getHeartbeatAt();

        // 뒤늦게 깨어난 A의 heartbeat는 무시되고 finish는 거부된다
        claimer.heartbeat(batch.getId(), staleClaim.executionToken());
        assertThat(settlementService.get(batch.getId()).getHeartbeatAt()).isEqualTo(heartbeatBefore);
        assertThatThrownBy(() -> claimer.finish(batch.getId(), staleClaim.executionToken(),
                Set.of(), "tester"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("소유권");
        assertThat(settlementService.get(batch.getId()).getStatus()).isEqualTo(SettlementStatus.REVERSED);
        assertThat(balanceOf(account)).isEqualTo(100_000);
    }

    @Test @DisplayName("중요2: 완료 후 늦게 들어온 거래는 대사에서 미정산으로 드러나고 재실행하면 추가 정산된다")
    void lateTransactionIsExposedAndSettledOnReexecute() {
        Account account = open(100_000);
        collect("dep", account, TransactionType.DEPOSIT, 10_000);
        SettlementBatch batch = settlementService.create("LATE" + suffix, DAY, "tester");
        settlementService.execute(batch.getId(), "tester");
        assertThat(balanceOf(account)).isEqualTo(110_000);
        assertThat(reconciliationService.reconcile(batch.getId()).balanced()).isTrue();

        // 완료 후 같은 영업일로 늦게 들어온 거래
        collect("late-dep", account, TransactionType.DEPOSIT, 5_000);
        ReconciliationService.Report report = reconciliationService.reconcile(batch.getId());
        assertThat(report.pendingTransactionCount()).isEqualTo(1);
        assertThat(report.balanced()).isFalse(); // 거짓 balanced 금지

        // 완료된 배치를 재실행하면 추가 정산된다
        SettlementBatch reopened = settlementService.execute(batch.getId(), "tester");
        assertThat(reopened.getStatus()).isEqualTo(SettlementStatus.COMPLETED);
        assertThat(balanceOf(account)).isEqualTo(115_000);
        assertThat(statusOf("late-dep")).isEqualTo(TransactionStatus.SETTLED);
        ReconciliationService.Report after = reconciliationService.reconcile(batch.getId());
        assertThat(after.pendingTransactionCount()).isZero();
        assertThat(after.balanced()).isTrue();
        assertThat(after.entryTotalNetAmount()).isEqualTo(15_000);
    }

    @Test @DisplayName("중요3: 정산 단위 사이에 실시간 이체가 끼어도 대사는 거짓 불일치를 내지 않는다")
    void realtimeBetweenUnitsDoesNotBreakReconciliation() {
        Account account = open(100_000);
        Account other = open(0);
        collect("dep", account, TransactionType.DEPOSIT, 10_000);
        SettlementBatch batch = settlementService.create("INTERVAL" + suffix, DAY, "tester");
        settlementService.execute(batch.getId(), "tester");
        assertThat(balanceOf(account)).isEqualTo(110_000);

        // 정산 반영 사이에 실시간 이체가 끼어 잔액 구간이 순액과 달라진다
        transferService.transfer("rt-interval" + suffix, account.getId(), other.getId(),
                30_000, "tester", null);
        assertThat(balanceOf(account)).isEqualTo(80_000);

        collect("late-dep", account, TransactionType.DEPOSIT, 5_000);
        settlementService.execute(batch.getId(), "tester"); // 추가 정산
        assertThat(balanceOf(account)).isEqualTo(85_000);

        SettlementEntry entry = entryRepo.findByBatchIdAndAccountId(batch.getId(), account.getId())
                .orElseThrow();
        // 구간(100,000 -> 85,000)은 순액(+15,000)과 다르지만 그건 실시간 이체 때문이다
        assertThat(entry.getBalanceAfter() - entry.getBalanceBefore()).isNotEqualTo(entry.getNetAmount());
        assertThat(entry.getAppliedDelta()).isEqualTo(entry.getNetAmount());
        assertThat(reconciliationService.reconcile(batch.getId()).balanced()).isTrue();
    }

    @Test @DisplayName("중요6: transferId 없는 이체 거래는 한쪽만 반영되지 않고 보류 사유가 남는다")
    void orphanTransferLegIsHeldWithReason() {
        Account account = open(100_000);
        // 수집 단계 방어를 우회한 구 데이터 상황을 직접 삽입으로 재현한다
        jdbc.update("insert into transactions (transaction_key, account_id, type, amount, "
                        + "business_date, requested_date, transfer_id, status, channel, created_at) "
                        + "values (?, ?, 'TRANSFER_OUT', ?, ?, ?, null, 'PENDING', 'COLLECTED', ?)",
                "orphan-out" + suffix, account.getId(), 30_000L,
                java.sql.Date.valueOf(DAY), java.sql.Date.valueOf(DAY),
                Timestamp.from(Instant.now()));
        SettlementBatch batch = settlementService.create("ORPHAN" + suffix, DAY, "tester");

        SettlementBatch result = settlementService.execute(batch.getId(), "tester");

        assertThat(result.getStatus()).isEqualTo(SettlementStatus.PARTIALLY_FAILED);
        assertThat(balanceOf(account)).isEqualTo(100_000); // 출금만 나가지 않는다
        assertThat(statusOf("orphan-out")).isEqualTo(TransactionStatus.PENDING);
        SettlementEntry entry = entryRepo.findByBatchIdAndAccountId(batch.getId(), account.getId())
                .orElseThrow();
        assertThat(entry.getStatus()).isEqualTo(EntryStatus.FAILED);
        assertThat(entry.getFailureReason()).contains("transferId 없는 이체");
        // 부분 실패 상태의 미정산 잔량은 대사에 건수로 드러난다
        assertThat(reconciliationService.reconcile(batch.getId()).pendingTransactionCount()).isEqualTo(1);
    }

    @Test @DisplayName("중요11: 한 계좌 거래가 IN 상한(1000건)을 넘어도 나눠 정산된다")
    void accountWithMoreThanInLimitTransactionsSettles() {
        Account account = open(0);
        int count = 1005;
        for (int i = 0; i < count; i++)
            collect("bulk-" + i, account, TransactionType.DEPOSIT, 100);
        SettlementBatch batch = settlementService.create("BULK" + suffix, DAY, "tester");

        SettlementBatch result = settlementService.execute(batch.getId(), "tester");

        assertThat(result.getStatus()).isEqualTo(SettlementStatus.COMPLETED);
        assertThat(balanceOf(account)).isEqualTo(count * 100L);
        assertThat(result.getSettledTransactionCount()).isEqualTo(count);
        assertThat(reconciliationService.reconcile(batch.getId()).balanced()).isTrue();
    }

    @Test @DisplayName("중요13: 고정 Clock 기준 하트비트 stale 경계는 타임아웃을 넘긴 뒤에만 stale이다")
    void heartbeatStaleBoundaryWithFixedClock() {
        Instant start = Instant.parse("2026-12-17T00:00:00Z");
        Clock fixed = Clock.fixed(start, ZoneOffset.UTC);
        SettlementBatch batch = new SettlementBatch("BOUNDARY" + suffix, DAY);
        batch.start(fixed.instant(), "token-1");
        Duration timeout = Duration.ofMinutes(5);

        assertThat(batch.isHeartbeatStale(start.plus(timeout).minusMillis(1), timeout)).isFalse();
        assertThat(batch.isHeartbeatStale(start.plus(timeout), timeout)).isFalse(); // 경계값은 아직 살아 있음
        assertThat(batch.isHeartbeatStale(start.plus(timeout).plusMillis(1), timeout)).isTrue();
        // 소유권 토큰 검사도 같은 경계에서 동작한다
        assertThat(batch.isExecutionOwner("token-1")).isTrue();
        assertThat(batch.isExecutionOwner("token-2")).isFalse();
        assertThat(batch.isExecutionOwner(null)).isFalse();
    }

    @Test @DisplayName("역분개 거부 사유에 계좌번호·잔액·금액이 노출되지 않는다")
    void reversalRejectionDoesNotExposeAccountOrBalance() {
        Account account = open(0);
        collect("dep", account, TransactionType.DEPOSIT, 50_000);
        SettlementBatch batch = settlementService.create("REV-MSG" + suffix, DAY, "tester");
        settlementService.execute(batch.getId(), "tester");
        assertThat(balanceOf(account)).isEqualTo(50_000);

        // 돈을 빼낸 뒤 역분개하면 잔액 부족으로 거부된다
        collect("wd", account, TransactionType.WITHDRAWAL, 50_000);
        SettlementBatch drain = settlementService.create("REV-DRAIN" + suffix, DAY, "tester");
        settlementService.execute(drain.getId(), "tester");
        assertThat(balanceOf(account)).isZero();

        assertThatThrownBy(() -> settlementService.reverse(batch.getId(), "tester", "취소"))
                .isInstanceOf(ReversalRejectedException.class)
                .hasMessageContaining("잔액 부족")
                .hasMessageNotContaining(account.getAccountNumber())
                .hasMessageNotContaining("50000")
                .hasMessageNotContaining("50,000");
    }
}
