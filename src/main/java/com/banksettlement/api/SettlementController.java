package com.banksettlement.api;
import com.banksettlement.application.*;
import com.banksettlement.domain.SettlementBatch;
import com.banksettlement.infrastructure.AuditLogRepository;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import java.util.List;
@RestController
@RequestMapping("/api")
public class SettlementController {
    private final AccountService accountService; private final TransactionService transactionService;
    private final SettlementService settlementService; private final ReconciliationService reconciliationService;
    private final FailureReportService failureReportService;
    private final AuditLogRepository auditLogs;
    public SettlementController(AccountService accountService, TransactionService transactionService,
                                SettlementService settlementService, ReconciliationService reconciliationService,
                                FailureReportService failureReportService, AuditLogRepository auditLogs) {
        this.accountService = accountService; this.transactionService = transactionService;
        this.settlementService = settlementService; this.reconciliationService = reconciliationService;
        this.failureReportService = failureReportService; this.auditLogs = auditLogs;
    }
    private Dtos.SettlementResponse response(SettlementBatch batch) {
        return Dtos.SettlementResponse.from(batch, settlementService.entriesOf(batch.getId()),
                settlementService.reversalEntriesOf(batch.getId()));
    }
    @PostMapping("/accounts") @ResponseStatus(HttpStatus.CREATED)
    public Dtos.AccountResponse openAccount(@Valid @RequestBody Dtos.OpenAccountRequest req) {
        return Dtos.AccountResponse.from(accountService.open(req.accountNumber(), req.ownerName(), req.openingBalance(), req.actor()));
    }
    @GetMapping("/accounts")
    public List<Dtos.AccountResponse> listAccounts() {
        return accountService.list().stream().map(Dtos.AccountResponse::from).toList();
    }
    @GetMapping("/accounts/{id}")
    public Dtos.AccountResponse getAccount(@PathVariable Long id) {
        return Dtos.AccountResponse.from(accountService.get(id));
    }
    @PostMapping("/transactions") @ResponseStatus(HttpStatus.CREATED)
    public Dtos.TransactionResponse collect(@Valid @RequestBody Dtos.CollectTransactionRequest req) {
        return Dtos.TransactionResponse.from(transactionService.collect(req.transactionKey(), req.accountId(),
                req.type(), req.amount(), req.businessDate(), req.transferId(), req.actor(),
                req.counterpartyName(), req.memo()));
    }
    @PostMapping("/settlements") @ResponseStatus(HttpStatus.CREATED)
    public Dtos.SettlementResponse createSettlement(@Valid @RequestBody Dtos.CreateSettlementRequest req) {
        return response(settlementService.create(req.settlementKey(), req.businessDate(), req.actor()));
    }
    @PostMapping("/settlements/{id}/execute")
    public Dtos.SettlementResponse execute(@PathVariable Long id, @Valid @RequestBody Dtos.ExecuteSettlementRequest req) {
        return response(settlementService.execute(id, req.actor()));
    }
    /** 역분개(정산 취소). 두 번 호출해도 한 번만 원복된다. */
    @PostMapping("/settlements/{id}/reverse")
    public Dtos.SettlementResponse reverse(@PathVariable Long id, @Valid @RequestBody Dtos.ReverseSettlementRequest req) {
        return response(settlementService.reverse(id, req.actor(), req.reason()));
    }
    /** 죽은 RUNNING 배치 수동 복구. 하트비트가 살아 있으면 409, 끊겼으면 이어받아 재개한다. */
    @PostMapping("/settlements/{id}/recover")
    public Dtos.SettlementResponse recover(@PathVariable Long id, @Valid @RequestBody Dtos.ExecuteSettlementRequest req) {
        return response(settlementService.recover(id, req.actor()));
    }
    /** 운영자용 실패 목록: 실패 계좌/사유/미정산 건수/실행 이력. */
    @GetMapping("/settlements/{id}/failures")
    public FailureReportService.Report failures(@PathVariable Long id) {
        return failureReportService.failuresOf(id);
    }
    /** 가장 최근 정산 배치. 화면의 정산 상태 카드가 쓴다. 배치가 없으면 404. */
    @GetMapping("/settlements/latest")
    public Dtos.SettlementResponse latestSettlement() {
        return response(settlementService.latest()
                .orElseThrow(() -> new NotFoundException("정산 배치가 아직 없습니다.")));
    }
    @GetMapping("/settlements/{id}")
    public Dtos.SettlementResponse getSettlement(@PathVariable Long id) {
        return response(settlementService.get(id));
    }
    @GetMapping("/settlements/{id}/reconciliation")
    public ReconciliationService.Report reconcile(@PathVariable Long id) {
        return reconciliationService.reconcile(id);
    }
    @GetMapping("/audit-logs")
    public List<Dtos.AuditLogResponse> auditLogs() {
        return auditLogs.findAllByOrderByIdDesc().stream().map(Dtos.AuditLogResponse::from).toList();
    }
}
