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
                req.type(), req.amount(), req.businessDate(), req.actor()));
    }
    @PostMapping("/settlements") @ResponseStatus(HttpStatus.CREATED)
    public Dtos.SettlementResponse createSettlement(@Valid @RequestBody Dtos.CreateSettlementRequest req) {
        SettlementBatch batch = settlementService.create(req.settlementKey(), req.businessDate(), req.actor());
        return Dtos.SettlementResponse.from(batch, settlementService.entriesOf(batch.getId()));
    }
    @PostMapping("/settlements/{id}/execute")
    public Dtos.SettlementResponse execute(@PathVariable Long id, @Valid @RequestBody Dtos.ExecuteSettlementRequest req) {
        SettlementBatch batch = settlementService.execute(id, req.actor());
        return Dtos.SettlementResponse.from(batch, settlementService.entriesOf(batch.getId()));
    }
    @GetMapping("/settlements/{id}")
    public Dtos.SettlementResponse getSettlement(@PathVariable Long id) {
        SettlementBatch batch = settlementService.get(id);
        return Dtos.SettlementResponse.from(batch, settlementService.entriesOf(batch.getId()));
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
