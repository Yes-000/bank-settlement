package com.banksettlement.api;
import com.banksettlement.application.OpsService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 운영 엔드포인트. Actuator 대신 필요한 헬스체크/메트릭만 단순하게 제공한다.
 * 둘 다 AdminAuthFilter를 탄다(기본 토큰 필수, demo 프로필에서는 조회 허용).
 * 메트릭은 계좌 수·미정산 건수 등 운영 정보라 공개하지 않는다.
 */
@RestController
@RequestMapping("/api")
public class OpsController {
    private final OpsService opsService;
    public OpsController(OpsService opsService) { this.opsService = opsService; }

    @GetMapping("/health")
    public ResponseEntity<OpsService.Health> health() {
        OpsService.Health health = opsService.health();
        return ResponseEntity.status(health.databaseReachable() ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .body(health);
    }

    @GetMapping("/metrics")
    public OpsService.Metrics metrics() { return opsService.metrics(); }
}
