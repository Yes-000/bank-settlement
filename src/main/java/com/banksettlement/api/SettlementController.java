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
    private final AuditLogRepository auditLogs;
    public SettlementController(AccountService accountService, TransactionService transactionService,
                                SettlementService settlementService, ReconciliationService reconciliationService,
                                AuditLogRepository auditLogs) {
        this.accountService = accountService; this.transactionService = transactionService;
        this.settlementService = settlementService; this.reconciliationService = reconciliationService;
        this.auditLogs = auditLogs;
    }
    private Dtos.SettlementResponse response(SettlementBatch batch) {
        return Dtos.SettlementResponse.from(batch, settlementService.entriesOf(batch.getId()),
                settlementService.reversalEntriesOf(batch.getId()));
    }
    @PostMapping("/accounts") @ResponseStatus(HttpStatus.CREATED)
    public Dtos.AccountResponse openAccount(@Valid @RequestBody Dtos.OpenAccountRequest req) {
        return Dtos.AccountResponse.from(accountService.open(req.accountNumber(), req.ownerName(), req.openingBalance(), req.actor()));
    }
    @GetMapping("/accounts/{id}")
    public Dtos.AccountResponse getAccount(@PathVariable Long id) {
        return Dtos.AccountResponse.from(accountService.get(id));
    }
    @PostMapping("/transactions") @ResponseStatus(HttpStatus.CREATED)
    public Dtos.TransactionResponse collect(@Valid @RequestBody Dtos.CollectTransactionRequest req) {
        return Dtos.TransactionResponse.from(transactionService.collect(req.transactionKey(), req.accountId(),
                req.type(), req.amount(), req.businessDate(), req.transferId(), req.actor()));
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
