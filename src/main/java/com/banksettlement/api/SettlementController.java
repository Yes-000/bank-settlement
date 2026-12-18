package com.banksettlement.api;
import com.banksettlement.application.*;
import com.banksettlement.config.AdminAuthFilter;
import com.banksettlement.domain.SettlementBatch;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import java.util.List;

/**
 * 정산 API. 인증·인가는 AdminAuthFilter가 맡고, 감사 로그 actor는 본문 값이 아니라
 * 인증 주체(admin/demo-readonly)를 쓴다(본문 actor는 위조 가능하므로 무시).
 * 목록 조회는 전부 상한을 둔다(감사 지적 중요10: 무제한 조회).
 */
@RestController
@RequestMapping("/api")
public class SettlementController {
    static final int MAX_PAGE_SIZE = 100;
    static final int MAX_ENTRY_LIMIT = 500;

    private final AccountService accountService; private final TransactionService transactionService;
    private final SettlementService settlementService; private final ReconciliationService reconciliationService;
    private final FailureReportService failureReportService; private final OpsService opsService;
    public SettlementController(AccountService accountService, TransactionService transactionService,
                                SettlementService settlementService, ReconciliationService reconciliationService,
                                FailureReportService failureReportService, OpsService opsService) {
        this.accountService = accountService; this.transactionService = transactionService;
        this.settlementService = settlementService; this.reconciliationService = reconciliationService;
        this.failureReportService = failureReportService; this.opsService = opsService;
    }

    static int clamp(int value, int max) { return Math.min(Math.max(value, 1), max); }

    /** entry/역분개 entry는 상한까지만 실어 보낸다. 전체가 필요하면 entryLimit을 올려 요청한다. */
    private Dtos.SettlementResponse response(SettlementBatch batch, int entryLimit) {
        int limit = clamp(entryLimit, MAX_ENTRY_LIMIT);
        var entries = settlementService.entriesOf(batch.getId());
        var reversalEntries = settlementService.reversalEntriesOf(batch.getId());
        return Dtos.SettlementResponse.from(batch,
                entries.subList(0, Math.min(limit, entries.size())),
                reversalEntries.subList(0, Math.min(limit, reversalEntries.size())));
    }

    @PostMapping("/accounts") @ResponseStatus(HttpStatus.CREATED)
    public Dtos.AccountResponse openAccount(@Valid @RequestBody Dtos.OpenAccountRequest req,
                                            HttpServletRequest request) {
        return Dtos.AccountResponse.from(accountService.open(req.accountNumber(), req.ownerName(),
                req.openingBalance(), AdminAuthFilter.actorOf(request)));
    }

    /** 계좌 목록(페이지네이션). page는 0부터, size 기본 50·최대 100. */
    @GetMapping("/accounts")
    public List<Dtos.AccountResponse> listAccounts(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        return accountService.list(page, clamp(size, MAX_PAGE_SIZE)).stream()
                .map(Dtos.AccountResponse::from).toList();
    }

    @GetMapping("/accounts/{id}")
    public Dtos.AccountResponse getAccount(@PathVariable Long id) {
        return Dtos.AccountResponse.from(accountService.get(id));
    }

    @PostMapping("/transactions") @ResponseStatus(HttpStatus.CREATED)
    public Dtos.TransactionResponse collect(@Valid @RequestBody Dtos.CollectTransactionRequest req,
                                            HttpServletRequest request) {
        return Dtos.TransactionResponse.from(transactionService.collect(req.transactionKey(), req.accountId(),
                req.type(), req.amount(), req.businessDate(), req.transferId(),
                AdminAuthFilter.actorOf(request), req.counterpartyName(), req.memo()));
    }

    @PostMapping("/settlements") @ResponseStatus(HttpStatus.CREATED)
    public Dtos.SettlementResponse createSettlement(@Valid @RequestBody Dtos.CreateSettlementRequest req,
                                                    @RequestParam(defaultValue = "100") int entryLimit,
                                                    HttpServletRequest request) {
        return response(settlementService.create(req.settlementKey(), req.businessDate(),
                AdminAuthFilter.actorOf(request)), entryLimit);
    }

    @PostMapping("/settlements/{id}/execute")
    public Dtos.SettlementResponse execute(@PathVariable Long id, @Valid @RequestBody Dtos.ExecuteSettlementRequest req,
                                           @RequestParam(defaultValue = "100") int entryLimit,
                                           HttpServletRequest request) {
        return response(settlementService.execute(id, AdminAuthFilter.actorOf(request)), entryLimit);
    }

    /** 역분개(정산 취소). 두 번 호출해도 한 번만 원복된다. */
    @PostMapping("/settlements/{id}/reverse")
    public Dtos.SettlementResponse reverse(@PathVariable Long id, @Valid @RequestBody Dtos.ReverseSettlementRequest req,
                                           @RequestParam(defaultValue = "100") int entryLimit,
                                           HttpServletRequest request) {
        return response(settlementService.reverse(id, AdminAuthFilter.actorOf(request), req.reason()), entryLimit);
    }

    /** 죽은 RUNNING 배치 수동 복구. 하트비트가 살아 있으면 409, 끊겼으면 이어받아 재개한다. */
    @PostMapping("/settlements/{id}/recover")
    public Dtos.SettlementResponse recover(@PathVariable Long id, @Valid @RequestBody Dtos.ExecuteSettlementRequest req,
                                           @RequestParam(defaultValue = "100") int entryLimit,
                                           HttpServletRequest request) {
        return response(settlementService.recover(id, AdminAuthFilter.actorOf(request)), entryLimit);
    }

    /** 운영자용 실패 목록: 실패 계좌/사유/미정산 건수/실행 이력. size 기본 100·최대 500. */
    @GetMapping("/settlements/{id}/failures")
    public FailureReportService.Report failures(@PathVariable Long id,
                                                @RequestParam(defaultValue = "100") int size) {
        return failureReportService.failuresOf(id, clamp(size, MAX_ENTRY_LIMIT));
    }

    /** 가장 최근 정산 배치. 화면의 정산 상태 카드가 쓴다. 배치가 없으면 404. */
    @GetMapping("/settlements/latest")
    public Dtos.SettlementResponse latestSettlement(@RequestParam(defaultValue = "100") int entryLimit) {
        return response(settlementService.latest()
                .orElseThrow(() -> new NotFoundException("정산 배치가 아직 없습니다.")), entryLimit);
    }

    @GetMapping("/settlements/{id}")
    public Dtos.SettlementResponse getSettlement(@PathVariable Long id,
                                                 @RequestParam(defaultValue = "100") int entryLimit) {
        return response(settlementService.get(id), entryLimit);
    }

    @GetMapping("/settlements/{id}/reconciliation")
    public ReconciliationService.Report reconcile(@PathVariable Long id) {
        return reconciliationService.reconcile(id);
    }

    /** 감사 로그(최신순 페이지네이션). page는 0부터, size 기본 50·최대 100. */
    @GetMapping("/audit-logs")
    public List<Dtos.AuditLogResponse> auditLogs(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        return opsService.auditLogs(Math.max(page, 0), clamp(size, MAX_PAGE_SIZE)).stream()
                .map(Dtos.AuditLogResponse::from).toList();
    }
}
