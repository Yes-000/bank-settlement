package com.banksettlement;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 화면(정적 리소스)과 화면이 쓰는 조회/데모 시드 API 검증.
 * 시드는 demo 프로필 + 관리자 토큰 + confirm=true에서만 돈다(ECC 감사 C3 수정).
 * 조회는 demo 프로필이라 토큰 없이 동작하는 것까지 함께 확인한다.
 */
@SpringBootTest(properties = "app.security.admin-token=test-admin-token")
@ActiveProfiles("demo") @AutoConfigureMockMvc
class DemoScreenTest extends SettlementTestSupport {
    @Autowired MockMvc mockMvc;

    @Test @DisplayName("루트에서 화면 HTML이 서빙된다")
    void servesScreen() throws Exception {
        // 루트는 index.html로 포워딩되므로(MockMvc 본문 없음) 정적 파일 자체를 검증한다
        mockMvc.perform(get("/index.html"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("view-home")))
                .andExpect(content().string(containsString("/api/transfers")))
                .andExpect(content().string(containsString("X-Admin-Token")))
                .andExpect(content().string(containsString("readonly-banner")));
    }

    @Test @DisplayName("데모 시드는 멱등하고 계좌 목록/한도 조회가 동작한다")
    void demoSeedIdempotent() throws Exception {
        String first = mockMvc.perform(post("/api/demo/seed?confirm=true")
                        .header("X-Admin-Token", "test-admin-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.myAccountId").isNumber())
                .andExpect(jsonPath("$.settlementId").isNumber())
                .andReturn().getResponse().getContentAsString();
        long myId = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(first).get("myAccountId").asLong();

        mockMvc.perform(post("/api/demo/seed?confirm=true")
                        .header("X-Admin-Token", "test-admin-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.alreadySeeded").value(true))
                .andExpect(jsonPath("$.myAccountId").value(myId));

        mockMvc.perform(get("/api/accounts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.accountNumber=='1000-0001-0001')]").exists());
        mockMvc.perform(get("/api/accounts/" + myId + "/transfer-limit"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dailyLimit").value(10_000_000))
                .andExpect(jsonPath("$.remainingToday").isNumber());
        mockMvc.perform(get("/api/accounts/" + myId + "/transactions?size=10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.counterpartyName=='회사 급여')]").exists())
                .andExpect(jsonPath("$.items[?(@.memo=='월세')]").exists());
        mockMvc.perform(get("/api/settlements/latest"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").isString());
    }
}
