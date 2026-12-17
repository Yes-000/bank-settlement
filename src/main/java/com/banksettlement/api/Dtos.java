package com.banksettlement.api;
import com.banksettlement.domain.*;
import jakarta.validation.constraints.*;
import java.time.*;
import java.util.List;
public final class Dtos {
    private Dtos() {}
    public record OpenAccountRequest(@NotBlank String accountNumber, @NotBlank String ownerName,
                                     @Min(0) long openingBalance, @NotBlank String actor) {}
    public record AccountResponse(Long id, String accountNumber, String ownerName, long balance) {
        static AccountResponse from(Account a) { return new AccountResponse(a.getId(), a.getAccountNumber(), a.getOwnerName(), a.getBalance()); }
    }
    /** transferId는 이체 쌍(TRANSFER_OUT/TRANSFER_IN)을 묶을 때만 쓴다. 없으면 단독 거래. */
    public record CollectTransactionRequest(@NotBlank String transactionKey, @NotNull Long accountId,
                                            @NotNull TransactionType type, @Min(1) long amount,
                                            @NotNull LocalDate businessDate, String transferId,
                                            @NotBlank String actor) {}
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
    public record CreateSettlementRequest(@NotBlank String settlementKey, @NotNull LocalDate businessDate,
                                          @NotBlank String actor) {}
    public record ExecuteSettlementRequest(@NotBlank String actor) {}
    /** 역분개 사유는 필수다. 왜 되돌렸는지가 기록에 남아야 한다. */
    public record ReverseSettlementRequest(@NotBlank String actor, @NotBlank String reason) {}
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
    public record AuditLogResponse(Long id, String actor, String action, String targetType, String targetId,
                                   String detail, Instant createdAt) {
        static AuditLogResponse from(AuditLog a) {
            return new AuditLogResponse(a.getId(), a.getActor(), a.getAction(), a.getTargetType(),
                    a.getTargetId(), a.getDetail(), a.getCreatedAt());
        }
    }
    public record ErrorResponse(String message) {}
}
