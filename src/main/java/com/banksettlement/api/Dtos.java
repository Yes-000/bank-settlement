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
    public record CollectTransactionRequest(@NotBlank String transactionKey, @NotNull Long accountId,
                                            @NotNull TransactionType type, @Min(1) long amount,
                                            @NotNull LocalDate businessDate, @NotBlank String actor) {}
    public record TransactionResponse(Long id, String transactionKey, Long accountId, TransactionType type,
                                      long amount, long signedAmount, LocalDate businessDate, TransactionStatus status) {
        static TransactionResponse from(Transaction t) {
            return new TransactionResponse(t.getId(), t.getTransactionKey(), t.getAccount().getId(), t.getType(),
                    t.getAmount(), t.signedAmount(), t.getBusinessDate(), t.getStatus());
        }
    }
    public record CreateSettlementRequest(@NotBlank String settlementKey, @NotNull LocalDate businessDate,
                                          @NotBlank String actor) {}
    public record ExecuteSettlementRequest(@NotBlank String actor) {}
    public record EntryResponse(Long accountId, String accountNumber, long netAmount, int transactionCount,
                                long balanceBefore, long balanceAfter, EntryStatus status, String failureReason) {
        static EntryResponse from(SettlementEntry e) {
            return new EntryResponse(e.getAccount().getId(), e.getAccount().getAccountNumber(), e.getNetAmount(),
                    e.getTransactionCount(), e.getBalanceBefore(), e.getBalanceAfter(), e.getStatus(), e.getFailureReason());
        }
    }
    public record SettlementResponse(Long id, String settlementKey, LocalDate businessDate, SettlementStatus status,
                                     long totalNetAmount, int settledTransactionCount, int failedAccountCount,
                                     List<EntryResponse> entries) {
        static SettlementResponse from(SettlementBatch b, List<SettlementEntry> entries) {
            return new SettlementResponse(b.getId(), b.getSettlementKey(), b.getBusinessDate(), b.getStatus(),
                    b.getTotalNetAmount(), b.getSettledTransactionCount(), b.getFailedAccountCount(),
                    entries.stream().map(EntryResponse::from).toList());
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
