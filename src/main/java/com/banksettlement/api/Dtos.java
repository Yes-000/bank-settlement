package com.banksettlement.api;
import com.banksettlement.application.AccountService;
import com.banksettlement.application.TransactionService;
import com.banksettlement.application.TransferService;
import com.banksettlement.domain.*;
import jakarta.validation.constraints.*;
import java.time.*;
import java.util.List;
public final class Dtos {
    private Dtos() {}

    /*
     * actor 필드 공통 주의(ECC 감사 C3): 클라이언트가 보낸 actor 값은 신뢰하지 않는다.
     * 서버가 인증 주체로 덮어쓰며 클라이언트 값은 무시한다. 하위호환을 위해 필드는
     * 남기되 @Deprecated로 표시한다. 실제 덮어쓰기는 컨트롤러(인증 도입) 쪽 책임이다.
     */

    /** 계좌번호는 숫자와 하이픈만 허용한다(따옴표 등 payload를 깨는 문자 차단). */
    public record OpenAccountRequest(
            @NotBlank @Size(min = 5, max = 30) @Pattern(regexp = "^[0-9]+(-[0-9]+)*$")
            String accountNumber,
            @NotBlank @Size(max = 50) String ownerName,
            @Min(0) @Max(AccountService.MAX_OPENING_BALANCE) long openingBalance,
            @Deprecated @Size(max = 50) String actor) {}
    public record AccountResponse(Long id, String accountNumber, String ownerName, long balance) {
        static AccountResponse from(Account a) { return new AccountResponse(a.getId(), a.getAccountNumber(), a.getOwnerName(), a.getBalance()); }
    }
    /**
     * transferId는 이체 쌍(TRANSFER_OUT/TRANSFER_IN)을 묶을 때 필수다.
     * transferId 없는 이체 거래는 수집 단계에서 400으로 거부된다.
     */
    public record CollectTransactionRequest(
            @NotBlank @Size(max = 80) String transactionKey,
            @NotNull @Positive Long accountId,
            @NotNull TransactionType type,
            @Min(1) @Max(TransactionService.MAX_AMOUNT) long amount,
            @NotNull LocalDate businessDate,
            @Size(max = 80) String transferId,
            @Deprecated @Size(max = 50) String actor,
            @Size(max = 100) String counterpartyName,
            @Size(max = 200) String memo) {}
    public record TransactionResponse(Long id, String transactionKey, Long accountId, TransactionType type,
                                      long amount, long signedAmount, LocalDate businessDate,
                                      LocalDate requestedBusinessDate, String transferId,
                                      TransactionStatus status) {
        static TransactionResponse from(Transaction t) {
            return new TransactionResponse(t.getId(), t.getTransactionKey(), t.getAccount().getId(), t.getType(),
                    t.getAmount(), t.signedAmount(), t.getBusinessDate(), t.getRequestedDate(),
                    t.getTransferId(), t.getStatus());
        }
    }
    public record CreateSettlementRequest(
            @NotBlank @Size(max = 80) String settlementKey,
            @NotNull LocalDate businessDate,
            @Deprecated @Size(max = 50) String actor) {}
    public record ExecuteSettlementRequest(@Deprecated @Size(max = 50) String actor) {}
    /** 역분개 사유는 필수다. 왜 되돌렸는지가 기록에 남아야 한다. */
    public record ReverseSettlementRequest(
            @Deprecated @Size(max = 50) String actor,
            @NotBlank @Size(max = 500) String reason) {}
    public record EntryResponse(Long accountId, String accountNumber, long netAmount, int transactionCount,
                                long balanceBefore, long balanceAfter, EntryStatus status, String failureReason,
                                int failureCount, Instant lastFailedAt) {
        static EntryResponse from(SettlementEntry e) {
            return new EntryResponse(e.getAccount().getId(), e.getAccount().getAccountNumber(), e.getNetAmount(),
                    e.getTransactionCount(), e.getBalanceBefore(), e.getBalanceAfter(), e.getStatus(),
                    e.getFailureReason(), e.getFailureCount(), e.getLastFailedAt());
        }
    }
    public record ReversalEntryResponse(Long accountId, String accountNumber, Long originalEntryId, long netAmount,
                                        long balanceBefore, long balanceAfter, String actor, String reason,
                                        Instant createdAt) {
        static ReversalEntryResponse from(ReversalEntry r) {
            return new ReversalEntryResponse(r.getAccount().getId(), r.getAccount().getAccountNumber(),
                    r.getOriginalEntry().getId(), r.getNetAmount(), r.getBalanceBefore(), r.getBalanceAfter(),
                    r.getActor(), r.getReason(), r.getCreatedAt());
        }
    }
    public record SettlementResponse(Long id, String settlementKey, LocalDate businessDate, SettlementStatus status,
                                     long totalNetAmount, int settledTransactionCount, int failedAccountCount,
                                     int recoveryCount, Instant heartbeatAt, Instant lastRecoveredAt,
                                     Instant reversedAt, String reversedBy, String reversalReason,
                                     List<EntryResponse> entries, List<ReversalEntryResponse> reversalEntries) {
        static SettlementResponse from(SettlementBatch b, List<SettlementEntry> entries,
                                       List<ReversalEntry> reversalEntries) {
            return new SettlementResponse(b.getId(), b.getSettlementKey(), b.getBusinessDate(), b.getStatus(),
                    b.getTotalNetAmount(), b.getSettledTransactionCount(), b.getFailedAccountCount(),
                    b.getRecoveryCount(), b.getHeartbeatAt(), b.getLastRecoveredAt(),
                    b.getReversedAt(), b.getReversedBy(), b.getReversalReason(),
                    entries.stream().map(EntryResponse::from).toList(),
                    reversalEntries.stream().map(ReversalEntryResponse::from).toList());
        }
    }
    /** 멱등성 키는 Idempotency-Key 헤더가 우선이고, 바디 값은 헤더를 못 보내는 클라이언트용이다. */
    public record TransferRequest(
            @Size(max = 64) String idempotencyKey,
            @NotNull @Positive Long fromAccountId,
            @NotNull @Positive Long toAccountId,
            @Min(1) @Max(TransferService.MAX_AMOUNT) long amount,
            @Deprecated @Size(max = 50) String actor,
            @Size(max = 200) String memo) {}
    public record TransferResponse(Long transferId, String idempotencyKey,
                                   Long fromAccountId, String fromAccountNumber,
                                   Long toAccountId, String toAccountNumber,
                                   long amount, long fromBalanceAfter, long toBalanceAfter,
                                   LocalDate businessDate, TransferStatus status,
                                   boolean replayed, List<RiskRule> flaggedRules, Instant createdAt) {
        static TransferResponse from(com.banksettlement.application.TransferExecutor.Result result) {
            Transfer t = result.transfer();
            return new TransferResponse(t.getId(), t.getIdempotencyKey(),
                    t.getFromAccount().getId(), t.getFromAccount().getAccountNumber(),
                    t.getToAccount().getId(), t.getToAccount().getAccountNumber(),
                    t.getAmount(), t.getFromBalanceAfter(), t.getToBalanceAfter(),
                    t.getBusinessDate(), t.getStatus(), result.replayed(),
                    result.flaggedRules(), t.getCreatedAt());
        }
    }
    public record HistoryItemResponse(Long transactionId, TransactionType type, long amount,
                                      long signedAmount, TransactionChannel channel,
                                      TransactionStatus status, Long balanceAfter,
                                      String counterpartyAccountNumber, String counterpartyName,
                                      String memo, String transferId,
                                      LocalDate businessDate, Instant createdAt) {
        static HistoryItemResponse from(Transaction t) {
            return new HistoryItemResponse(t.getId(), t.getType(), t.getAmount(), t.signedAmount(),
                    t.getChannel(), t.getStatus(), t.getBalanceAfter(),
                    t.getCounterpartyAccount() == null ? null
                            : t.getCounterpartyAccount().getAccountNumber(),
                    t.getCounterpartyName(), t.getMemo(),
                    t.getTransferId(), t.getBusinessDate(), t.getCreatedAt());
        }
    }
    public record HistoryResponse(Long accountId, List<HistoryItemResponse> items,
                                  Long nextCursor, boolean hasMore) {}
    public record RiskFlagResponse(Long id, Long transferId, Long accountId, String accountNumber,
                                   RiskRule rule, String detail, Instant createdAt) {
        static RiskFlagResponse from(TransferRiskFlag f) {
            return new RiskFlagResponse(f.getId(), f.getTransfer().getId(), f.getAccount().getId(),
                    f.getAccount().getAccountNumber(), f.getRule(), f.getDetail(), f.getCreatedAt());
        }
    }
    public record OutboxEventResponse(Long id, String eventType, String aggregateType, Long aggregateId,
                                      String payload, OutboxStatus status, int attemptCount,
                                      String lastError, Instant createdAt, Instant sentAt) {
        static OutboxEventResponse from(OutboxEvent e) {
            return new OutboxEventResponse(e.getId(), e.getEventType(), e.getAggregateType(),
                    e.getAggregateId(), e.getPayload(), e.getStatus(), e.getAttemptCount(),
                    e.getLastError(), e.getCreatedAt(), e.getSentAt());
        }
    }
    public record AuditLogResponse(Long id, String actor, String action, String targetType, String targetId,
                                   String detail, Instant createdAt) {
        static AuditLogResponse from(AuditLog a) {
            return new AuditLogResponse(a.getId(), a.getActor(), a.getAction(), a.getTargetType(),
                    a.getTargetId(), a.getDetail(), a.getCreatedAt());
        }
    }
    public record ErrorResponse(String message) {}
}
