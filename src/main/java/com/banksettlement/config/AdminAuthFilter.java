package com.banksettlement.config;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 인증·인가 + 보안 헤더 + 레이트 리밋 + 본문 크기 제한 (ECC 감사 C3/사소 지적 수정).
 *
 * Spring Security 스타터가 없어 서블릿 필터로 구현한다. 정책:
 * - 관리자 토큰은 환경변수 ADMIN_TOKEN(app.security.admin-token)으로만 받는다. 기본값 없음.
 * - 변경 API(POST/PUT/PATCH/DELETE)는 토큰 필수. 토큰이 설정되지 않았으면 503으로 닫힌다(fail-closed).
 * - 조회 API도 기본은 토큰 필수. 단 demo 프로필에서는 조회만 토큰 없이 허용(읽기 전용 공개 데모)하고
 *   변경은 403으로 막는다. 예외는 데모 시드(POST /api/demo/seed) 하나로, demo 프로필 + 토큰이 모두 필요하다.
 * - 인증 주체(actor)는 요청 본문이 아니라 이 필터가 정한다: "admin" 또는 "demo-readonly".
 *   컨트롤러는 {@link #actorOf(HttpServletRequest)}만 쓰고 본문의 actor 값은 무시한다.
 * - 정적 화면(/index.html 등)은 토큰 입력 UI를 띄워야 하므로 인증 없이 서빙한다.
 *   화면이 부르는 /api/** 는 위 규칙을 그대로 탄다.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AdminAuthFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(AdminAuthFilter.class);

    public static final String TOKEN_HEADER = "X-Admin-Token";
    public static final String ACTOR_ATTRIBUTE = "authenticatedActor";
    public static final String ADMIN_ACTOR = "admin";
    public static final String DEMO_ACTOR = "demo-readonly";

    private static final Set<String> MUTATING_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");
    private static final String DEMO_SEED_PATH = "/api/demo/seed";

    private final String adminToken;
    private final boolean demoProfile;
    private final int rateLimitPerMinute;
    private final long maxBodyBytes;

    /** IP별 고정 윈도 카운터. 단일 인스턴스 전제의 간단한 제한이다(다중 인스턴스면 공유 저장소 필요). */
    private final ConcurrentHashMap<String, long[]> windows = new ConcurrentHashMap<>();

    public AdminAuthFilter(
            @Value("${app.security.admin-token:${ADMIN_TOKEN:}}") String adminToken,
            @Value("${app.security.rate-limit-per-minute:${RATE_LIMIT_PER_MINUTE:300}}") int rateLimitPerMinute,
            @Value("${app.security.max-body-bytes:65536}") long maxBodyBytes,
            Environment environment) {
        this.adminToken = adminToken == null ? "" : adminToken.trim();
        this.demoProfile = environment.acceptsProfiles(Profiles.of("demo"));
        if (rateLimitPerMinute < 1)
            throw new IllegalArgumentException("app.security.rate-limit-per-minute는 1 이상이어야 합니다: " + rateLimitPerMinute);
        if (maxBodyBytes < 1024)
            throw new IllegalArgumentException("app.security.max-body-bytes는 1024 이상이어야 합니다: " + maxBodyBytes);
        this.rateLimitPerMinute = rateLimitPerMinute;
        this.maxBodyBytes = maxBodyBytes;
        if (this.adminToken.isEmpty() && !demoProfile)
            log.warn("ADMIN_TOKEN이 설정되지 않았습니다. /api/** 는 503으로 닫힙니다(fail-closed). "
                    + "공개 읽기 전용으로 열려면 demo 프로필을 쓰세요.");
        if (demoProfile)
            log.info("demo 프로필: 조회는 토큰 없이 허용하고 변경은 차단합니다(데모 시드만 토큰 필요).");
    }

    /** 컨트롤러가 감사 로그 actor로 써야 하는 인증 주체. 본문 actor는 절대 쓰지 않는다. */
    public static String actorOf(HttpServletRequest request) {
        Object actor = request.getAttribute(ACTOR_ATTRIBUTE);
        return actor instanceof String s ? s : "unknown";
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        addSecurityHeaders(request, response);
        String path = request.getRequestURI();
        if (!path.startsWith("/api/")) { // 정적 화면 등: 헤더만 붙이고 통과
            chain.doFilter(request, response);
            return;
        }
        boolean mutating = MUTATING_METHODS.contains(request.getMethod());
        if (mutating) {
            if (request.getContentLengthLong() > maxBodyBytes) {
                reject(response, 413, "요청 본문이 너무 큽니다. 최대 " + maxBodyBytes + "바이트까지 허용합니다.");
                return;
            }
            if (!allowWithinRateLimit(request.getRemoteAddr())) {
                response.setHeader("Retry-After", "60");
                reject(response, 429, "변경 요청이 너무 잦습니다. 잠시 뒤 다시 시도해 주세요.");
                return;
            }
        }

        boolean tokenValid = isTokenValid(request.getHeader(TOKEN_HEADER));
        if (demoProfile) {
            if (!mutating) {
                request.setAttribute(ACTOR_ATTRIBUTE, tokenValid ? ADMIN_ACTOR : DEMO_ACTOR);
                chain.doFilter(request, response);
                return;
            }
            // demo 프로필에서 유일하게 열리는 변경: 토큰을 가진 본인의 데모 시드
            if (DEMO_SEED_PATH.equals(path) && "POST".equals(request.getMethod())) {
                if (adminToken.isEmpty()) {
                    reject(response, 503, "ADMIN_TOKEN이 설정되지 않아 데모 시드를 실행할 수 없습니다.");
                    return;
                }
                if (!tokenValid) {
                    reject(response, 401, "관리자 토큰(X-Admin-Token 헤더)이 필요합니다.");
                    return;
                }
                request.setAttribute(ACTOR_ATTRIBUTE, ADMIN_ACTOR);
                chain.doFilter(request, response);
                return;
            }
            reject(response, 403, "읽기 전용 데모입니다. 데이터 변경은 허용되지 않습니다.");
            return;
        }

        if (adminToken.isEmpty()) { // fail-closed: 토큰 미설정이면 조회·변경 모두 닫는다
            reject(response, 503, "ADMIN_TOKEN이 설정되지 않아 API가 닫혀 있습니다. "
                    + "환경변수 ADMIN_TOKEN을 설정하거나 demo 프로필(읽기 전용)로 실행하세요.");
            return;
        }
        if (!tokenValid) {
            reject(response, 401, "관리자 토큰(X-Admin-Token 헤더)이 필요하거나 올바르지 않습니다.");
            return;
        }
        request.setAttribute(ACTOR_ATTRIBUTE, ADMIN_ACTOR);
        chain.doFilter(request, response);
    }

    private boolean isTokenValid(String presented) {
        if (adminToken.isEmpty() || presented == null || presented.isBlank()) return false;
        // 상수 시간 비교로 토큰 추측 타이밍 공격을 막는다
        return MessageDigest.isEqual(
                adminToken.getBytes(StandardCharsets.UTF_8),
                presented.trim().getBytes(StandardCharsets.UTF_8));
    }

    private boolean allowWithinRateLimit(String remoteAddr) {
        String key = remoteAddr == null ? "unknown" : remoteAddr;
        long nowMinute = System.currentTimeMillis() / 60_000L;
        if (windows.size() > 10_000) // 오래된 윈도 정리(메모리 누수 방지)
            windows.entrySet().removeIf(e -> e.getValue()[0] < nowMinute);
        long[] window = windows.compute(key, (k, existing) ->
                existing == null || existing[0] != nowMinute
                        ? new long[]{nowMinute, 1}
                        : new long[]{nowMinute, existing[1] + 1});
        return window[1] <= rateLimitPerMinute;
    }

    private void addSecurityHeaders(HttpServletRequest request, HttpServletResponse response) {
        // 화면은 인라인 스크립트/스타일을 쓰므로 unsafe-inline이 필요하다.
        // 외부 리소스는 전부 차단해 XSS가 나도 외부 전송·프레임 삽입이 안 되게 한다.
        response.setHeader("Content-Security-Policy",
                "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; "
                        + "img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; "
                        + "base-uri 'self'; form-action 'self'; object-src 'none'");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Permissions-Policy", "camera=(), microphone=(), geolocation=()");
        if (request.getRequestURI().startsWith("/api/"))
            response.setHeader("Cache-Control", "no-store");
    }

    private void reject(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"message\":\"" + message.replace("\"", "'") + "\"}");
    }
}
