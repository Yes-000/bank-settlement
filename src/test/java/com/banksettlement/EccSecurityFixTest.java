package com.banksettlement;
import com.banksettlement.config.SettlementProperties;
import com.banksettlement.config.TransferProperties;
import com.banksettlement.domain.BusinessCalendar;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import java.time.LocalDate;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * ECC 감사 C3(인증 전무)·중요10(무제한 조회)·사소 지적(헤더/레이트 리밋/본문 크기/설정 폴백) 수정 검증.
 * 토큰은 테스트 전용 값이며 실제 배포 토큰과 무관하다.
 */
@SpringBootTest(properties = "app.security.admin-token=test-admin-token")
@AutoConfigureMockMvc
class EccSecurityFixTest extends SettlementTestSupport {
    static final String TOKEN = "test-admin-token";
    @Autowired MockMvc mockMvc;

    private String openAccountBody(String number, String actor) {
        return "{\"accountNumber\":\"" + number + "\",\"ownerName\":\"홍길동\","
                + "\"openingBalance\":100000,\"actor\":\"" + actor + "\"}";
    }

    @Test @DisplayName("토큰 없이 변경 API를 부르면 401, 틀린 토큰도 401이다")
    void mutationRequiresToken() throws Exception {
        mockMvc.perform(post("/api/accounts").contentType("application/json")
                        .content(openAccountBody("900-0001" + suffix, "tester")))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/accounts").contentType("application/json")
                        .header("X-Admin-Token", "wrong-token")
                        .content(openAccountBody("900-0001" + suffix, "tester")))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/transfers").contentType("application/json")
                        .header("Idempotency-Key", "no-token" + suffix)
                        .content("{\"fromAccountId\":1,\"toAccountId\":2,\"amount\":1000,\"actor\":\"tester\"}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/outbox-events/relay"))
                .andExpect(status().isUnauthorized());
    }

    @Test @DisplayName("토큰 없이 조회 API를 부르면 401이다")
    void readRequiresToken() throws Exception {
        mockMvc.perform(get("/api/accounts")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/audit-logs")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/metrics")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/outbox-events")).andExpect(status().isUnauthorized());
    }

    @Test @DisplayName("올바른 토큰이면 변경·조회가 통과한다")
    void validTokenPasses() throws Exception {
        mockMvc.perform(post("/api/accounts").contentType("application/json")
                        .header("X-Admin-Token", TOKEN)
                        .content(openAccountBody("900-0002" + suffix, "tester")))
                .andExpect(status().isCreated());
        mockMvc.perform(get("/api/accounts").header("X-Admin-Token", TOKEN))
                .andExpect(status().isOk());
    }

    @Test @DisplayName("본문 actor를 위조해도 감사 로그에는 인증 주체 admin이 남는다")
    void actorForgeryIgnored() throws Exception {
        mockMvc.perform(post("/api/accounts").contentType("application/json")
                        .header("X-Admin-Token", TOKEN)
                        .content(openAccountBody("900-0003" + suffix, "hacker")))
                .andExpect(status().isCreated());
        assertThat(auditLogs.findAll()).isNotEmpty()
                .allSatisfy(log -> assertThat(log.getActor()).isEqualTo("admin"));
    }

    @Test @DisplayName("계좌·감사 로그 목록은 size 상한이 적용된다")
    void listPaginationCaps() throws Exception {
        for (int i = 0; i < 3; i++)
            mockMvc.perform(post("/api/accounts").contentType("application/json")
                            .header("X-Admin-Token", TOKEN)
                            .content(openAccountBody("900-001" + i + suffix, "tester")))
                    .andExpect(status().isCreated());
        mockMvc.perform(get("/api/accounts?size=2").header("X-Admin-Token", TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2));
        mockMvc.perform(get("/api/accounts?page=1&size=2").header("X-Admin-Token", TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1));
        // 상한(100)을 넘는 size를 줘도 에러가 아니라 클램프된다
        mockMvc.perform(get("/api/accounts?size=10000").header("X-Admin-Token", TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(3));
        mockMvc.perform(get("/api/audit-logs?size=1").header("X-Admin-Token", TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1));
    }

    @Test @DisplayName("보안 헤더가 붙고, 너무 큰 본문은 413이다")
    void securityHeadersAndBodyLimit() throws Exception {
        mockMvc.perform(get("/index.html"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Security-Policy", containsString("default-src 'self'")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("X-Frame-Options", "DENY"));
        String huge = "{\"accountNumber\":\"" + "9".repeat(70_000)
                + "\",\"ownerName\":\"홍길동\",\"openingBalance\":0,\"actor\":\"tester\"}";
        mockMvc.perform(post("/api/accounts").contentType("application/json")
                        .header("X-Admin-Token", TOKEN).content(huge))
                .andExpect(status().isPayloadTooLarge());
    }

    @Test @DisplayName("명시적으로 잘못된 설정값은 조용히 기본값으로 돌아가지 않고 예외가 난다")
    void invalidPropertiesFailFast() {
        assertThatThrownBy(() -> new TransferProperties.Limits(0L, 10_000_000L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TransferProperties(
                new TransferProperties.Limits(5_000_000L, 1_000_000L), null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SettlementProperties.Execution(0, 100, 5_000, null))
                .isInstanceOf(IllegalArgumentException.class);
        // 값이 없으면 기본값은 그대로 동작한다
        assertThat(new TransferProperties.Limits(null, null).daily()).isEqualTo(10_000_000L);
    }

    @Test @DisplayName("공휴일 데이터 범위 밖 연도도 주말 판정은 동작한다(경고 로그만 남는다)")
    void calendarBeyondCoverageStillWorks() {
        BusinessCalendar calendar = new BusinessCalendar(Set.of(LocalDate.of(2027, 12, 25)));
        assertThat(calendar.maxHolidayYear()).isEqualTo(2027);
        // 2028-01-03은 월요일
        assertThat(calendar.isBusinessDay(LocalDate.of(2028, 1, 3))).isTrue();
        assertThat(calendar.rollForward(LocalDate.of(2028, 1, 1)))
                .isEqualTo(LocalDate.of(2028, 1, 3));
    }
}

/** demo 프로필: 조회는 토큰 없이, 변경은 토큰이 있어도 403. 시드만 토큰+confirm으로 열린다. */
@SpringBootTest(properties = "app.security.admin-token=test-admin-token")
@ActiveProfiles("demo")
@AutoConfigureMockMvc
class DemoProfileSecurityTest extends SettlementTestSupport {
    @Autowired MockMvc mockMvc;

    @Test @DisplayName("demo 프로필에서는 조회만 토큰 없이 허용된다")
    void demoReadOnly() throws Exception {
        mockMvc.perform(get("/api/accounts")).andExpect(status().isOk());
        mockMvc.perform(get("/api/metrics")).andExpect(status().isOk());
        mockMvc.perform(post("/api/accounts").contentType("application/json")
                        .content("{\"accountNumber\":\"900-1001" + suffix
                                + "\",\"ownerName\":\"홍길동\",\"openingBalance\":0,\"actor\":\"tester\"}"))
                .andExpect(status().isForbidden());
        // 관리자 토큰이 있어도 demo 프로필에서는 변경이 막힌다(공개 데모 보호)
        mockMvc.perform(post("/api/accounts").contentType("application/json")
                        .header("X-Admin-Token", EccSecurityFixTest.TOKEN)
                        .content("{\"accountNumber\":\"900-1001" + suffix
                                + "\",\"ownerName\":\"홍길동\",\"openingBalance\":0,\"actor\":\"tester\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/transfers").contentType("application/json")
                        .header("X-Admin-Token", EccSecurityFixTest.TOKEN)
                        .header("Idempotency-Key", "demo" + suffix)
                        .content("{\"fromAccountId\":1,\"toAccountId\":2,\"amount\":1000,\"actor\":\"tester\"}"))
                .andExpect(status().isForbidden());
    }

    @Test @DisplayName("데모 시드는 토큰과 confirm=true가 모두 있어야 실행된다")
    void demoSeedGuard() throws Exception {
        mockMvc.perform(post("/api/demo/seed?confirm=true"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/demo/seed")
                        .header("X-Admin-Token", EccSecurityFixTest.TOKEN))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/demo/seed?confirm=true")
                        .header("X-Admin-Token", EccSecurityFixTest.TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.myAccountId").isNumber());
    }
}

/** 토큰 미설정: fail-closed로 API 전체가 503으로 닫힌다. */
@SpringBootTest(properties = "app.security.admin-token=")
@AutoConfigureMockMvc
class NoTokenFailClosedTest extends SettlementTestSupport {
    @Autowired MockMvc mockMvc;

    @Test @DisplayName("ADMIN_TOKEN이 없으면 조회·변경 모두 503이다")
    void failClosedWithoutToken() throws Exception {
        mockMvc.perform(get("/api/accounts")).andExpect(status().isServiceUnavailable());
        mockMvc.perform(post("/api/accounts").contentType("application/json")
                        .content("{\"accountNumber\":\"900-2001" + suffix
                                + "\",\"ownerName\":\"홍길동\",\"openingBalance\":0,\"actor\":\"tester\"}"))
                .andExpect(status().isServiceUnavailable());
        // 정적 화면은 토큰 입력 UI를 띄워야 하므로 열린다
        mockMvc.perform(get("/index.html")).andExpect(status().isOk());
    }
}

/** 레이트 리밋: 분당 상한을 넘긴 변경 요청은 429다. */
@SpringBootTest(properties = {
        "app.security.admin-token=test-admin-token",
        "app.security.rate-limit-per-minute=3"})
@AutoConfigureMockMvc
class RateLimitTest extends SettlementTestSupport {
    @Autowired MockMvc mockMvc;

    @Test @DisplayName("변경 API 레이트 리밋을 넘으면 429다")
    void rateLimit() throws Exception {
        for (int i = 0; i < 3; i++)
            mockMvc.perform(post("/api/accounts").contentType("application/json")
                            .header("X-Admin-Token", EccSecurityFixTest.TOKEN)
                            .content("{\"accountNumber\":\"900-300" + i + suffix
                                    + "\",\"ownerName\":\"홍길동\",\"openingBalance\":0,\"actor\":\"tester\"}"))
                    .andExpect(status().isCreated());
        mockMvc.perform(post("/api/accounts").contentType("application/json")
                        .header("X-Admin-Token", EccSecurityFixTest.TOKEN)
                        .content("{\"accountNumber\":\"900-3009" + suffix
                                + "\",\"ownerName\":\"홍길동\",\"openingBalance\":0,\"actor\":\"tester\"}"))
                .andExpect(status().isTooManyRequests());
    }
}
