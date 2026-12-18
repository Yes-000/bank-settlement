package com.banksettlement.api;
import com.banksettlement.application.*;
import com.banksettlement.config.AdminAuthFilter;
import com.banksettlement.domain.OutboxStatus;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.List;

/**
 * 실시간 이체(제품 레이어) API.
 * 멱등성 키는 Idempotency-Key 헤더로 받는 것이 기본이다.
 * 같은 키 재전송은 새 이체를 만들지 않고 기존 결과를 200으로 돌려준다(최초는 201).
 * 인증은 AdminAuthFilter, 감사 로그 actor는 인증 주체를 쓴다(본문 actor 무시).
 */
@RestController
@RequestMapping("/api")
public class TransferController {
    private final TransferService transferService;
    private final OutboxRelayService outboxRelayService;

    public TransferController(TransferService transferService, OutboxRelayService outboxRelayService) {
        this.transferService = transferService; this.outboxRelayService = outboxRelayService;
    }

    @PostMapping("/transfers")
    public ResponseEntity<Dtos.TransferResponse> transfer(
            @RequestHeader(value = "Idempotency-Key", required = false) String headerKey,
            @Valid @RequestBody Dtos.TransferRequest req,
            HttpServletRequest request) {
        String key = resolveKey(headerKey, req.idempotencyKey());
        TransferExecutor.Result result = transferService.transfer(key, req.fromAccountId(),
                req.toAccountId(), req.amount(), AdminAuthFilter.actorOf(request), req.memo());
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(Dtos.TransferResponse.from(result));
    }

    private String resolveKey(String headerKey, String bodyKey) {
        boolean hasHeader = headerKey != null && !headerKey.isBlank();
        boolean hasBody = bodyKey != null && !bodyKey.isBlank();
        if (hasHeader && hasBody && !headerKey.equals(bodyKey))
            throw new IllegalArgumentException("헤더와 바디의 멱등성 키가 서로 다릅니다.");
        if (!hasHeader && !hasBody)
            throw new IllegalArgumentException("멱등성 키(Idempotency-Key 헤더)가 필요합니다.");
        return hasHeader ? headerKey : bodyKey;
    }

    /** 오늘 이체 한도 현황. 화면 홈의 한도 표시가 쓴다. */
    @GetMapping("/accounts/{id}/transfer-limit")
    public TransferService.LimitStatus transferLimit(@PathVariable Long id) {
        return transferService.limitStatus(id);
    }

    /** 거래내역 커서 페이지네이션(최신순). cursor는 직전 페이지의 nextCursor를 그대로 넣는다. size 최대 100. */
    @GetMapping("/accounts/{id}/transactions")
    public Dtos.HistoryResponse history(@PathVariable Long id,
                                        @RequestParam(required = false) Long cursor,
                                        @RequestParam(defaultValue = "20") int size) {
        TransferService.HistoryPage page = transferService.history(id, cursor,
                SettlementController.clamp(size, SettlementController.MAX_PAGE_SIZE));
        return new Dtos.HistoryResponse(id,
                page.items().stream().map(Dtos.HistoryItemResponse::from).toList(),
                page.nextCursor(), page.hasMore());
    }

    /** 이상거래 플래그 조회(최신순, 계좌 필터 선택). size 최대 100. */
    @GetMapping("/risk-flags")
    public List<Dtos.RiskFlagResponse> riskFlags(@RequestParam(required = false) Long accountId,
                                                 @RequestParam(defaultValue = "50") int size) {
        return transferService.riskFlags(accountId,
                SettlementController.clamp(size, SettlementController.MAX_PAGE_SIZE)).stream()
                .map(Dtos.RiskFlagResponse::from).toList();
    }

    /** 아웃박스 이벤트 조회(운영용, 상태 필터 선택). size 최대 100. payload 원문이 나가므로 토큰 필수. */
    @GetMapping("/outbox-events")
    public List<Dtos.OutboxEventResponse> outboxEvents(
            @RequestParam(required = false) OutboxStatus status,
            @RequestParam(defaultValue = "50") int size) {
        return outboxRelayService.recentEvents(status,
                SettlementController.clamp(size, SettlementController.MAX_PAGE_SIZE)).stream()
                .map(Dtos.OutboxEventResponse::from).toList();
    }

    /** 아웃박스 수동 발송. 스케줄러와 같은 경로를 탄다. limit 최대 500. */
    @PostMapping("/outbox-events/relay")
    public OutboxRelayService.RelayResult relayOutbox(
            @RequestParam(defaultValue = "100") int limit) {
        return outboxRelayService.relayPending(SettlementController.clamp(limit, 500));
    }
}
