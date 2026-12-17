package com.banksettlement;
import org.junit.jupiter.api.*;
import com.banksettlement.infrastructure.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.ObjectMapper;

@SpringBootTest @AutoConfigureMockMvc
class SettlementApiTest {
    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired AccountRepository accountRepo; @Autowired TransactionRepository txRepo;
    @Autowired SettlementBatchRepository batchRepo; @Autowired SettlementEntryRepository entryRepo;
    @Autowired AuditLogRepository auditRepo;
    @BeforeEach void clean() {
        entryRepo.deleteAll(); txRepo.deleteAll(); batchRepo.deleteAll(); auditRepo.deleteAll(); accountRepo.deleteAll();
    }

    @Test @DisplayName("API로 계좌 개설→거래 수집→정산→대사까지 흐른다")
    void fullFlow() throws Exception {
        String accountJson = mockMvc.perform(post("/api/accounts").contentType(MediaType.APPLICATION_JSON).content("""
                {"accountNumber":"999-888-777","ownerName":"김토스","openingBalance":200000,"actor":"tester"}"""))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.balance").value(200000))
                .andReturn().getResponse().getContentAsString();
        long accountId = objectMapper.readTree(accountJson).get("id").asLong();

        mockMvc.perform(post("/api/transactions").contentType(MediaType.APPLICATION_JSON).content("""
                {"transactionKey":"api-1","accountId":%d,"type":"DEPOSIT","amount":30000,"businessDate":"2026-12-17","actor":"tester"}"""
                .formatted(accountId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.signedAmount").value(30000));

        String batchJson = mockMvc.perform(post("/api/settlements").contentType(MediaType.APPLICATION_JSON).content("""
                {"settlementKey":"2026-12-17-DAILY","businessDate":"2026-12-17","actor":"tester"}"""))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("READY"))
                .andReturn().getResponse().getContentAsString();
        long batchId = objectMapper.readTree(batchJson).get("id").asLong();

        mockMvc.perform(post("/api/settlements/" + batchId + "/execute").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"actor\":\"tester\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.totalNetAmount").value(30000));

        // 두 번 실행해도 결과 동일
        mockMvc.perform(post("/api/settlements/" + batchId + "/execute").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"actor\":\"tester\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalNetAmount").value(30000));

        mockMvc.perform(get("/api/accounts/" + accountId))
                .andExpect(jsonPath("$.balance").value(230000));
        mockMvc.perform(get("/api/settlements/" + batchId + "/reconciliation"))
                .andExpect(jsonPath("$.balanced").value(true));
        mockMvc.perform(get("/api/audit-logs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].action").exists());
    }

    @Test @DisplayName("잘못된 요청은 400, 없는 배치는 404")
    void errorResponses() throws Exception {
        mockMvc.perform(post("/api/transactions").contentType(MediaType.APPLICATION_JSON).content("""
                {"transactionKey":"","accountId":1,"type":"DEPOSIT","amount":0,"businessDate":"2026-12-17","actor":"tester"}"""))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/settlements/999999"))
                .andExpect(status().isNotFound());
    }
}
