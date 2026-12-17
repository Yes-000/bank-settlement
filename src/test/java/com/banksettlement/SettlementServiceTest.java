package com.banksettlement;
import com.banksettlement.application.*;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.LocalDate;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
class SettlementServiceTest {
    @Autowired AccountService accountService;
    @Autowired TransactionService transactionService;
    @Autowired SettlementService settlementService;
    @Autowired ReconciliationService reconciliationService;
    @Autowired TransactionRepository transactions;
    @Autowired AccountRepository accountRepo;
    @Autowired SettlementBatchRepository batchRepo;
    @Autowired SettlementEntryRepository entryRepo;
    @Autowired AuditLogRepository auditLogs;
    @Autowired ReversalEntryRepository reversalRepo;
    @Autowired TransferRepository transferRepo;
    @Autowired OutboxEventRepository outboxRepo;
    @Autowired TransferRiskFlagRepository riskFlagRepo;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate txTemplate;

    static final LocalDate DAY = LocalDate.of(2026, 12, 17);
    static int sequence = 0;
    String suffix;

    @BeforeEach void setUp() {
        suffix = "-" + (++sequence);
        riskFlagRepo.deleteAll(); outboxRepo.deleteAll(); reversalRepo.deleteAll(); entryRepo.deleteAll();
        transactions.deleteAll(); transferRepo.deleteAll(); batchRepo.deleteAll();
        auditLogs.deleteAll(); accountRepo.deleteAll();
    }
    Account open(long balance) {
        return accountService.open("110-222" + suffix + "-" + System.nanoTime() % 100000, "홍길동", balance, "tester");
    }
    void collect(String key, Account account, TransactionType type, long amount) {
        transactionService.collect(key + suffix, account.getId(), type, amount, DAY, "tester");
    }

    @Test @DisplayName("정산을 두 번 실행해도 잔액은 한 번만 반영된다(실행 멱등성)")
    void executeTwiceIsIdempotent() {
        Account account = open(100_000);
        collect("dep-1", account, TransactionType.DEPOSIT, 50_000);
        collect("wd-1", account, TransactionType.WITHDRAWAL, 20_000);
        SettlementBatch batch = settlementService.create("DAILY" + suffix, DAY, "tester");

        SettlementBatch first = settlementService.execute(batch.getId(), "tester");
        SettlementBatch second = settlementService.execute(batch.getId(), "tester");

        assertThat(first.getStatus()).isEqualTo(SettlementStatus.COMPLETED);
        assertThat(second.getStatus()).isEqualTo(SettlementStatus.COMPLETED);
        assertThat(accountService.get(account.getId()).getBalance()).isEqualTo(130_000);
        assertThat(second.getTotalNetAmount()).isEqualTo(30_000);
        assertThat(second.getSettledTransactionCount()).isEqualTo(2);
    }

    @Test @DisplayName("같은 거래 키로 두 번 수집해도 한 건만 적재된다(수집 멱등성)")
    void duplicateTransactionKeyCollectedOnce() {
        Account account = open(0);
        collect("dup", account, TransactionType.DEPOSIT, 10_000);
        collect("dup", account, TransactionType.DEPOSIT, 10_000);
        assertThat(transactions.countByTransactionKey("dup" + suffix)).isEqualTo(1);
    }

    @Test @DisplayName("같은 정산 키로 두 번 생성해도 배치는 하나다(생성 멱등성)")
    void duplicateSettlementKeyCreatedOnce() {
        SettlementBatch a = settlementService.create("SAME" + suffix, DAY, "tester");
        SettlementBatch b = settlementService.create("SAME" + suffix, DAY, "tester");
        assertThat(b.getId()).isEqualTo(a.getId());
    }

    @Test @DisplayName("한 계좌가 잔액 부족으로 실패해도 다른 계좌는 정산되고, 재처리하면 실패분만 반영된다")
    void partialFailureThenRetry() {
        Account ok = open(100_000);
        Account short_ = open(10_000);
        collect("ok-dep", ok, TransactionType.DEPOSIT, 30_000);
        collect("short-wd", short_, TransactionType.WITHDRAWAL, 50_000); // 잔액 부족
        SettlementBatch batch = settlementService.create("PARTIAL" + suffix, DAY, "tester");

        SettlementBatch first = settlementService.execute(batch.getId(), "tester");
        assertThat(first.getStatus()).isEqualTo(SettlementStatus.PARTIALLY_FAILED);
        assertThat(first.getFailedAccountCount()).isEqualTo(1);
        assertThat(accountService.get(ok.getId()).getBalance()).isEqualTo(130_000);
        assertThat(accountService.get(short_.getId()).getBalance()).isEqualTo(10_000);
        // 실패 계좌 거래는 PENDING으로 남아 재처리 대상이다
        assertThat(transactions.findByTransactionKey("short-wd" + suffix).orElseThrow().getStatus())
                .isEqualTo(TransactionStatus.PENDING);

        // 다음 영업일 입금이 아니라 같은 영업일 추가 입금으로 잔액을 채운 뒤 재처리
        collect("short-dep", short_, TransactionType.DEPOSIT, 60_000);
        SettlementBatch retried = settlementService.execute(batch.getId(), "tester");

        assertThat(retried.getStatus()).isEqualTo(SettlementStatus.COMPLETED);
        assertThat(accountService.get(short_.getId()).getBalance()).isEqualTo(20_000); // 10,000 + 60,000 - 50,000
        assertThat(accountService.get(ok.getId()).getBalance()).isEqualTo(130_000); // 성공 계좌는 다시 반영되지 않음
    }

    @Test @DisplayName("대사: 정상 정산은 balanced, entry가 오염되면 불일치를 잡아낸다")
    void reconciliationDetectsMismatch() {
        Account account = open(100_000);
        collect("rec-dep", account, TransactionType.TRANSFER_IN, 40_000);
        collect("rec-out", account, TransactionType.TRANSFER_OUT, 15_000);
        SettlementBatch batch = settlementService.create("REC" + suffix, DAY, "tester");
        settlementService.execute(batch.getId(), "tester");

        ReconciliationService.Report ok = reconciliationService.reconcile(batch.getId());
        assertThat(ok.balanced()).isTrue();
        assertThat(ok.entryTotalNetAmount()).isEqualTo(25_000);
        assertThat(ok.transactionTotalNetAmount()).isEqualTo(25_000);

        // 운영 사고 상황을 재현: entry 순액을 DB에서 직접 오염시킨다
        txTemplate.executeWithoutResult(status -> entityManager
                .createNativeQuery("update settlement_entries set net_amount = net_amount + 1 where batch_id = :id")
                .setParameter("id", batch.getId()).executeUpdate());

        ReconciliationService.Report broken = reconciliationService.reconcile(batch.getId());
        assertThat(broken.balanced()).isFalse();
        assertThat(broken.mismatches()).hasSize(1);
        assertThat(broken.mismatches().get(0).accountId()).isEqualTo(account.getId());
    }

    @Test @DisplayName("실행 중인 배치를 또 실행하면 막힌다(동시 실행 방지)")
    void runningBatchCannotExecuteAgain() {
        SettlementBatch batch = settlementService.create("RUNNING" + suffix, DAY, "tester");
        txTemplate.executeWithoutResult(status -> entityManager
                .createNativeQuery("update settlement_batches set status = 'RUNNING' where id = :id")
                .setParameter("id", batch.getId()).executeUpdate());
        assertThatThrownBy(() -> settlementService.execute(batch.getId(), "tester"))
                .isInstanceOf(SettlementAlreadyRunningException.class);
    }

    @Test @DisplayName("금액이 0 이하인 거래는 수집 단계에서 거부된다")
    void nonPositiveAmountRejected() {
        Account account = open(0);
        assertThatThrownBy(() -> collect("zero", account, TransactionType.DEPOSIT, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test @DisplayName("계좌 개설부터 정산 완료까지 감사 로그가 남는다")
    void auditTrailRecorded() {
        Account account = open(50_000);
        collect("audit-dep", account, TransactionType.DEPOSIT, 5_000);
        SettlementBatch batch = settlementService.create("AUDIT" + suffix, DAY, "operator-kim");
        settlementService.execute(batch.getId(), "operator-kim");
        assertThat(auditLogs.findAllByOrderByIdDesc())
                .anyMatch(a -> a.getAction().equals("SETTLEMENT_FINISHED")
                        && a.getTargetId().equals("AUDIT" + suffix)
                        && a.getActor().equals("operator-kim"));
    }
}
