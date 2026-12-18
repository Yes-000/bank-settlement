package com.banksettlement;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 실시간 이체 API 검증: 멱등성 키 헤더, 재전송 200, 오류 상태 코드, 내역/플래그/아웃박스 조회. */
@SpringBootTest @AutoConfigureMockMvc
class TransferApiTest extends SettlementTestSupport {
    @Autowired WebApplicationContext wac; MockMvc mockMvc;
    @BeforeEach void auth() { mockMvc = MockMvcBuilders.webAppContextSetup(wac).defaultRequest(get("/").header("X-Admin-Token", "test-admin-token")).build(); }
    @Autowired ObjectMapper objectMapper;

    private long openAccount(String number, long balance) throws Exception {
        String json = mockMvc.perform(post("/api/accounts").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"accountNumber":"%s","ownerName":"김토스","openingBalance":%d,"actor":"tester"}"""
                                .formatted(number, balance)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(json).get("id").asLong();
    }

    @Test @DisplayName("이체 API: 최초 201, 같은 키 재전송 200, 잔액 한 번만 반영")
    void transferApiIdempotency() throws Exception {
        long fromId = openAccount("110-1" + suffix, 200_000);
        long toId = openAccount("110-2" + suffix, 0);
        String body = """
                {"fromAccountId":%d,"toAccountId":%d,"amount":30000,"actor":"tester","memo":"점심값"}"""
                .formatted(fromId, toId);

        mockMvc.perform(post("/api/transfers").header("Idempotency-Key", "api-key" + suffix)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.replayed").value(false))
                .andExpect(jsonPath("$.fromBalanceAfter").value(170_000))
                .andExpect(jsonPath("$.toBalanceAfter").value(30_000));

        mockMvc.perform(post("/api/transfers").header("Idempotency-Key", "api-key" + suffix)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(true));

        mockMvc.perform(get("/api/accounts/" + fromId))
                .andExpect(jsonPath("$.balance").value(170_000));
    }

    @Test @DisplayName("멱등성 키가 없으면 400, 잔액 부족은 422, 키 재사용 충돌은 409")
    void transferApiErrors() throws Exception {
        long fromId = openAccount("110-3" + suffix, 10_000);
        long toId = openAccount("110-4" + suffix, 0);
        String body = """
                {"fromAccountId":%d,"toAccountId":%d,"amount":30000,"actor":"tester"}"""
                .formatted(fromId, toId);

        mockMvc.perform(post("/api/transfers").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/transfers").header("Idempotency-Key", "api-poor" + suffix)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("잔액 부족")));

        String okBody = """
                {"fromAccountId":%d,"toAccountId":%d,"amount":5000,"actor":"tester"}"""
                .formatted(fromId, toId);
        mockMvc.perform(post("/api/transfers").header("Idempotency-Key", "api-conflict" + suffix)
                        .contentType(MediaType.APPLICATION_JSON).content(okBody))
                .andExpect(status().isCreated());
        String conflictBody = """
                {"fromAccountId":%d,"toAccountId":%d,"amount":6000,"actor":"tester"}"""
                .formatted(fromId, toId);
        mockMvc.perform(post("/api/transfers").header("Idempotency-Key", "api-conflict" + suffix)
                        .contentType(MediaType.APPLICATION_JSON).content(conflictBody))
                .andExpect(status().isConflict());
    }

    @Test @DisplayName("거래내역 커서 조회와 아웃박스 수동 발송 API가 흐른다")
    void historyAndOutboxApi() throws Exception {
        long fromId = openAccount("110-5" + suffix, 200_000);
        long toId = openAccount("110-6" + suffix, 0);
        for (int i = 1; i <= 3; i++) {
            mockMvc.perform(post("/api/transfers").header("Idempotency-Key", "api-hist-" + i + suffix)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"fromAccountId":%d,"toAccountId":%d,"amount":%d,"actor":"tester"}"""
                                    .formatted(fromId, toId, 1_000 * i)))
                    .andExpect(status().isCreated());
        }

        String pageJson = mockMvc.perform(get("/api/accounts/" + fromId + "/transactions")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].amount").value(3_000))
                .andExpect(jsonPath("$.items[0].channel").value("REALTIME"))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andReturn().getResponse().getContentAsString();
        long cursor = objectMapper.readTree(pageJson).get("nextCursor").asLong();

        mockMvc.perform(get("/api/accounts/" + fromId + "/transactions")
                        .param("size", "2").param("cursor", String.valueOf(cursor)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].amount").value(1_000))
                .andExpect(jsonPath("$.hasMore").value(false));

        mockMvc.perform(get("/api/outbox-events").param("status", "PENDING"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3));
        mockMvc.perform(post("/api/outbox-events/relay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sent").value(3));
        mockMvc.perform(get("/api/outbox-events").param("status", "SENT"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3));
    }
}
