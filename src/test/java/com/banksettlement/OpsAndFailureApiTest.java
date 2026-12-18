package com.banksettlement;
import com.banksettlement.domain.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 운영자용 실패 목록 API와 헬스체크/메트릭 검증.
 * API는 관리자 토큰이 필요하므로(ECC 감사 C3 수정) 모든 호출에 테스트 토큰을 붙인다.
 */
@SpringBootTest(properties = "app.security.admin-token=test-admin-token")
@AutoConfigureMockMvc
class OpsAndFailureApiTest extends SettlementTestSupport {
    @Autowired MockMvc mockMvc;

    @Test @DisplayName("실패 목록 API가 실패 계좌/사유/미정산 건수/실행 이력을 보여준다")
    void failureListApi() throws Exception {
        Account ok = open(100_000);
        Account short_ = open(10_000);
        collect("dep", ok, TransactionType.DEPOSIT, 10_000);
        collect("wd", short_, TransactionType.WITHDRAWAL, 50_000);
        SettlementBatch batch = settlementService.create("FAIL-LIST" + suffix, DAY, "tester");
        settlementService.execute(batch.getId(), "tester");
        settlementService.execute(batch.getId(), "tester"); // 재처리도 실패해 이력이 쌓인다

        mockMvc.perform(get("/api/settlements/{id}/failures", batch.getId())
                        .header("X-Admin-Token", "test-admin-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PARTIALLY_FAILED"))
                .andExpect(jsonPath("$.failedAccountCount").value(1))
                .andExpect(jsonPath("$.failures[0].accountId").value(short_.getId()))
                .andExpect(jsonPath("$.failures[0].failureReason").exists())
                .andExpect(jsonPath("$.failures[0].failureCount").value(2))
                .andExpect(jsonPath("$.failures[0].pendingTransactionCount").value(1))
                .andExpect(jsonPath("$.executionHistory[0].action").value("SETTLEMENT_CREATED"));

        mockMvc.perform(get("/api/settlements/{id}/failures", 999_999_999L)
                        .header("X-Admin-Token", "test-admin-token"))
                .andExpect(status().isNotFound());
    }

    @Test @DisplayName("헬스체크와 메트릭이 현재 상태를 보여준다")
    void healthAndMetrics() throws Exception {
        Account account = open(100_000);
        collect("dep", account, TransactionType.DEPOSIT, 10_000);
        SettlementBatch batch = settlementService.create("OPS" + suffix, DAY, "tester");
        settlementService.execute(batch.getId(), "tester");

        mockMvc.perform(get("/api/health").header("X-Admin-Token", "test-admin-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.databaseReachable").value(true));
        mockMvc.perform(get("/api/metrics").header("X-Admin-Token", "test-admin-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountCount").value(1))
                .andExpect(jsonPath("$.settledTransactionCount").value(1))
                .andExpect(jsonPath("$.pendingTransactionCount").value(0))
                .andExpect(jsonPath("$.batchesByStatus.COMPLETED").value(1))
                .andExpect(jsonPath("$.failedEntryCount").value(0));
    }

    @Test @DisplayName("완료된 배치 복구 API는 멱등하게 기존 결과를 돌려준다")
    void recoverApiRejectsAliveBatch() throws Exception {
        Account account = open(100_000);
        collect("dep", account, TransactionType.DEPOSIT, 10_000);
        SettlementBatch batch = settlementService.create("OPS-REC" + suffix, DAY, "tester");
        settlementService.execute(batch.getId(), "tester");
        // 완료된 배치 복구는 멱등하게 기존 결과를 돌려준다
        mockMvc.perform(post("/api/settlements/{id}/recover", batch.getId())
                        .header("X-Admin-Token", "test-admin-token")
                        .contentType("application/json").content("{\"actor\":\"operator\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.recoveryCount").value(0));
    }
}
