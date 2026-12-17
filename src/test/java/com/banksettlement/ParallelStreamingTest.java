package com.banksettlement;
import com.banksettlement.domain.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

/**
 * 병렬 청크 처리 + 커서 스트리밍 검증.
 * 페이지 크기(50)보다 거래가 많고 청크(30계좌)보다 계좌가 많아
 * 커서 페이지와 병렬 청크가 실제로 여러 개로 나뉘는 조건에서 결과가 정확한지 본다.
 */
@SpringBootTest
@TestPropertySource(properties = {
        "settlement.execution.parallelism=4",
        "settlement.execution.chunk-size=30",
        "settlement.execution.page-size=50"})
class ParallelStreamingTest extends SettlementTestSupport {

    @Test @DisplayName("병렬 청크와 커서 페이지로 나눠 처리해도 결과는 순차 처리와 같다")
    void parallelChunksProduceExactResult() {
        int accountCount = 120;
        List<Account> accounts = new ArrayList<>();
        for (int i = 0; i < accountCount; i++) {
            Account account = open(100_000);
            collect("dep-" + i, account, TransactionType.DEPOSIT, 10_000);
            collect("wd-" + i, account, TransactionType.WITHDRAWAL, 3_000);
            accounts.add(account);
        }
        // 잔액 부족 계좌 5개: 부분 실패 격리가 병렬에서도 유지돼야 한다
        List<Account> shortAccounts = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Account account = open(1_000);
            collect("short-" + i, account, TransactionType.WITHDRAWAL, 50_000);
            shortAccounts.add(account);
        }
        // 이체 쌍 10개: 원자성이 유지돼야 한다
        for (int i = 0; i < 10; i++) {
            collectTransfer("tr-out-" + i, accounts.get(i), TransactionType.TRANSFER_OUT, 5_000, "tr-" + i);
            collectTransfer("tr-in-" + i, accounts.get(60 + i), TransactionType.TRANSFER_IN, 5_000, "tr-" + i);
        }

        SettlementBatch batch = settlementService.create("PARALLEL" + suffix, DAY, "tester");
        SettlementBatch result = settlementService.execute(batch.getId(), "tester");

        assertThat(result.getStatus()).isEqualTo(SettlementStatus.PARTIALLY_FAILED);
        assertThat(result.getFailedAccountCount()).isEqualTo(5);
        for (int i = 0; i < accountCount; i++) {
            long expected = 107_000; // 100,000 + 10,000 - 3,000
            if (i < 10) expected -= 5_000;
            if (i >= 60 && i < 70) expected += 5_000;
            assertThat(balanceOf(accounts.get(i))).isEqualTo(expected);
        }
        for (Account account : shortAccounts)
            assertThat(balanceOf(account)).isEqualTo(1_000);
        assertThat(settlementService.entriesOf(batch.getId())).hasSize(accountCount + 5);
        assertThat(reconciliationService.reconcile(batch.getId()).balanced()).isTrue();

        // 재실행해도 실패분만 다시 시도하고 성공 계좌는 중복 반영되지 않는다
        settlementService.execute(batch.getId(), "tester");
        assertThat(balanceOf(accounts.get(0))).isEqualTo(102_000);
        assertThat(reconciliationService.reconcile(batch.getId()).balanced()).isTrue();
    }
}
