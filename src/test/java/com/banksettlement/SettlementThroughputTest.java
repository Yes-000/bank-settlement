package com.banksettlement;
import com.banksettlement.domain.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

/**
 * 처리량 측정. 수집(적재)은 제외하고 정산 실행(execute) 시간만 잰다.
 * 대량 데이터는 수집 API가 아니라 JDBC 배치 삽입으로 준비한다(준비 시간은 측정에 포함되지 않음).
 * 규모는 시스템 프로퍼티로 바꿀 수 있다: -Dbenchmark.accounts=10000 -Dbenchmark.txPerAccount=10
 *
 * 주의: 테스트 DB는 H2 인메모리다. 운영 PostgreSQL 숫자가 아니며, README에도 그렇게 명시한다.
 */
@SpringBootTest
class SettlementThroughputTest extends SettlementTestSupport {
    @Autowired JdbcTemplate jdbc;

    private static final long OPENING_BALANCE = 1_000_000L;
    // 계좌당 거래 구성: 입금 5건 x 10,000 + 출금 5건 x 3,000 = 순액 +35,000 (txPerAccount=10 기준)
    private static long netPerAccount(int txPerAccount) {
        int deposits = (txPerAccount + 1) / 2, withdrawals = txPerAccount - deposits;
        return deposits * 10_000L - withdrawals * 3_000L;
    }

    /** JDBC로 계좌/거래를 직접 적재한다. id는 생성 시퀀스와 겹치지 않게 큰 오프셋을 쓴다. */
    private void seed(long idOffset, int accountCount, int txPerAccount, LocalDate day, String keyPrefix) {
        List<Object[]> accountRows = new ArrayList<>(accountCount);
        for (int i = 0; i < accountCount; i++)
            accountRows.add(new Object[]{idOffset + i, keyPrefix + "-" + i, "벤치마크", OPENING_BALANCE, 0});
        jdbc.batchUpdate("insert into accounts (id, account_number, owner_name, balance, version) values (?,?,?,?,?)",
                accountRows);

        List<Object[]> txRows = new ArrayList<>(accountCount * txPerAccount);
        long txId = idOffset;
        Timestamp now = Timestamp.from(Instant.now());
        for (int i = 0; i < accountCount; i++) {
            for (int j = 0; j < txPerAccount; j++) {
                boolean deposit = j % 2 == 0;
                txRows.add(new Object[]{txId++, keyPrefix + "-tx-" + i + "-" + j, idOffset + i,
                        deposit ? "DEPOSIT" : "WITHDRAWAL", deposit ? 10_000L : 3_000L,
                        java.sql.Date.valueOf(day), null, "PENDING", null, now});
            }
        }
        jdbc.batchUpdate("insert into transactions (id, transaction_key, account_id, type, amount,"
                + " business_date, transfer_id, status, settlement_batch_id, created_at)"
                + " values (?,?,?,?,?,?,?,?,?,?)", txRows);
    }

    @Test @DisplayName("대량 거래 정산 처리량 측정")
    void measureSettlementThroughput() {
        int accountCount = Integer.getInteger("benchmark.accounts", 10_000);
        int txPerAccount = Integer.getInteger("benchmark.txPerAccount", 10);
        int transactionCount = accountCount * txPerAccount;

        // 워밍업: JIT/Hibernate 초기화를 측정에서 빼기 위해 작은 배치를 먼저 정산한다
        LocalDate warmupDay = DAY.minusDays(1);
        seed(500_000L, 100, txPerAccount, warmupDay, "warmup" + suffix);
        SettlementBatch warmup = settlementService.create("BENCH-WARMUP" + suffix, warmupDay, "benchmark");
        settlementService.execute(warmup.getId(), "benchmark");

        seed(1_000_000L, accountCount, txPerAccount, DAY, "bench" + suffix);
        SettlementBatch batch = settlementService.create("BENCH" + suffix, DAY, "benchmark");

        long started = System.nanoTime();
        SettlementBatch result = settlementService.execute(batch.getId(), "benchmark");
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(result.getStatus()).isEqualTo(SettlementStatus.COMPLETED);
        assertThat(result.getSettledTransactionCount()).isEqualTo(transactionCount);
        assertThat(result.getTotalNetAmount()).isEqualTo(accountCount * netPerAccount(txPerAccount));
        Long balanceSum = jdbc.queryForObject(
                "select sum(balance) from accounts where id >= 1000000 and id < ?", Long.class,
                1_000_000L + accountCount);
        assertThat(balanceSum).isEqualTo(accountCount * (OPENING_BALANCE + netPerAccount(txPerAccount)));

        System.out.printf("[BENCHMARK] accounts=%d transactions=%d elapsedMs=%d txPerSec=%d%n",
                accountCount, transactionCount, elapsedMs,
                elapsedMs == 0 ? transactionCount : transactionCount * 1000L / elapsedMs);
    }
}
