package com.banksettlement.application;
import com.banksettlement.config.TransferProperties;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;

/**
 * 실시간 이체 한 건을 하나의 DB 트랜잭션으로 실행한다.
 *
 * 한 트랜잭션 안에서 일어나는 일:
 * 1) 두 계좌를 id 오름차순으로 잠근다(정산 배치와 같은 순서라 교착이 없다).
 * 2) 멱등성 키를 다시 확인한다. 같은 키의 동시 요청은 계좌 잠금에서 직렬화되므로
 *    두 번째 요청은 여기서 기존 이체를 보고 그대로 돌려준다.
 * 3) 한도(1회/1일)와 잔액을 검증한다. 1일 누적 합계도 계좌 잠금 아래에서 읽으므로
 *    동시 이체가 한도를 함께 넘기는 경합이 없다.
 * 4) 잔액을 즉시 반영하고, 거래 행 2건(TRANSFER_OUT/IN)을 SETTLED·REALTIME으로 기록한다.
 *    밤 정산 배치는 PENDING만 처리하므로 이 거래들을 다시 반영하지 않는다.
 * 5) 이상거래 플래그와 알림 아웃박스 이벤트를 같은 트랜잭션에 기록한다.
 *    돈이 움직였으면 알림 이벤트도 반드시 존재한다.
 */
@Component
public class TransferExecutor {
    /** 1일 한도와 영업일 귀속의 기준 시간대. 은행 업무 날짜는 한국 시간 기준이다. */
    static final ZoneId ZONE = ZoneId.of("Asia/Seoul");

    private final AccountRepository accounts; private final TransferRepository transfers;
    private final TransactionRepository transactions; private final OutboxEventRepository outboxEvents;
    private final TransferRiskFlagRepository riskFlags; private final AuditLogRepository auditLogs;
    private final BusinessCalendar calendar; private final TransferProperties properties;
    private final Clock clock; private final ObjectMapper objectMapper;

    public TransferExecutor(AccountRepository accounts, TransferRepository transfers,
                            TransactionRepository transactions, OutboxEventRepository outboxEvents,
                            TransferRiskFlagRepository riskFlags, AuditLogRepository auditLogs,
                            BusinessCalendar calendar, TransferProperties properties, Clock clock,
                            ObjectMapper objectMapper) {
        this.accounts = accounts; this.transfers = transfers; this.transactions = transactions;
        this.outboxEvents = outboxEvents; this.riskFlags = riskFlags; this.auditLogs = auditLogs;
        this.calendar = calendar; this.properties = properties; this.clock = clock;
        this.objectMapper = objectMapper;
    }

    public record Result(Transfer transfer, boolean replayed, List<RiskRule> flaggedRules) {}

    @Transactional
    public Result execute(String idempotencyKey, Long fromAccountId, Long toAccountId,
                          long amount, String actor, String memo) {
        // 빠른 경로: 이미 완료된 이체면 잠금 없이 기존 결과를 돌려준다.
        Optional<Transfer> existing = transfers.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) return replay(existing.get(), fromAccountId, toAccountId, amount);

        // 계좌 잠금은 항상 id 오름차순. 정산 청크/이체 단위/역분개와 같은 순서다.
        List<Long> lockOrder = java.util.stream.Stream.of(fromAccountId, toAccountId).sorted().toList();
        Map<Long, Account> locked = new HashMap<>();
        accounts.findAllByIdForUpdate(lockOrder).forEach(a -> locked.put(a.getId(), a));
        Account from = locked.get(fromAccountId);
        if (from == null) throw new NotFoundException("계좌를 찾을 수 없습니다: " + fromAccountId);
        Account to = locked.get(toAccountId);
        if (to == null) throw new NotFoundException("계좌를 찾을 수 없습니다: " + toAccountId);

        // 잠금 뒤 재확인: 같은 키의 동시 요청 중 먼저 커밋된 쪽이 있으면 그 결과를 돌려준다.
        existing = transfers.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) return replay(existing.get(), fromAccountId, toAccountId, amount);

        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, ZONE);
        checkLimits(from, amount, today);
        if (from.getBalance() < amount)
            throw new InsufficientBalanceException(from.getAccountNumber(), from.getBalance(), -amount);

        from.applyNet(-amount);
        to.applyNet(amount);
        LocalDate businessDate = calendar.rollForward(today);

        // saveAndFlush로 유니크 제약 위반을 커밋 시점이 아니라 여기서 드러낸다.
        // (다른 계좌 쌍이 같은 키를 동시에 쓴 경우의 최종 방어선)
        Transfer transfer = transfers.saveAndFlush(new Transfer(idempotencyKey, from, to, amount,
                from.getBalance(), to.getBalance(), businessDate, today, actor, memo, now));

        String transferId = "rt:" + idempotencyKey;
        transactions.save(Transaction.realtime("rt-out:" + idempotencyKey, from,
                TransactionType.TRANSFER_OUT, amount, businessDate, today, transferId, to,
                from.getBalance(), now, memo));
        transactions.save(Transaction.realtime("rt-in:" + idempotencyKey, to,
                TransactionType.TRANSFER_IN, amount, businessDate, today, transferId, from,
                to.getBalance(), now, memo));

        List<RiskRule> flagged = flagIfSuspicious(transfer, from, amount, now);

        outboxEvents.save(new OutboxEvent("TRANSFER_COMPLETED", "TRANSFER", transfer.getId(),
                payload(transfer, from, to), now));
        auditLogs.save(new AuditLog(actor, "TRANSFER_COMPLETED", "TRANSFER", idempotencyKey,
                from.getAccountNumber() + " → " + to.getAccountNumber() + " " + amount + "원"
                        + (flagged.isEmpty() ? "" : ", 이상거래 플래그 " + flagged)));
        return new Result(transfer, false, flagged);
    }

    private Result replay(Transfer existing, Long fromAccountId, Long toAccountId, long amount) {
        if (!existing.matches(fromAccountId, toAccountId, amount))
            throw new IdempotencyConflictException(existing.getIdempotencyKey());
        List<RiskRule> flagged = riskFlags.findByTransferIdOrderByIdAsc(existing.getId()).stream()
                .map(TransferRiskFlag::getRule).toList();
        return new Result(existing, true, flagged);
    }

    private void checkLimits(Account from, long amount, LocalDate today) {
        long perTransaction = properties.limits().perTransaction();
        if (amount > perTransaction)
            throw new TransferLimitExceededException(
                    "1회 이체 한도를 초과했습니다. 한도 " + perTransaction + "원, 요청 " + amount + "원");
        long daily = properties.limits().daily();
        long usedToday = transfers.sumAmountByFromAccountAndTransferDate(from.getId(), today);
        // usedToday + amount 오버플로를 피하려고 뺄셈 형태로 비교한다.
        if (usedToday >= daily || amount > daily - usedToday)
            throw new TransferLimitExceededException(
                    "1일 이체 한도를 초과했습니다. 한도 " + daily + "원, 오늘 사용 " + usedToday
                            + "원, 남은 한도 " + Math.max(0, daily - usedToday) + "원, 요청 " + amount + "원");
    }

    /** 이상거래 플래그는 차단이 아니라 기록이다. 이체 자체는 이미 반영된 뒤에 판단한다. */
    private List<RiskRule> flagIfSuspicious(Transfer transfer, Account from, long amount, Instant now) {
        List<RiskRule> flagged = new ArrayList<>();
        long highThreshold = properties.risk().highAmountThreshold();
        if (amount >= highThreshold) {
            riskFlags.save(new TransferRiskFlag(transfer, from, RiskRule.HIGH_AMOUNT,
                    "고액 이체 " + amount + "원 (기준 " + highThreshold + "원 이상)", now));
            flagged.add(RiskRule.HIGH_AMOUNT);
        }
        Duration window = properties.risk().rapidWindow();
        int threshold = properties.risk().rapidCountThreshold();
        long recentCount = transfers.countByFromAccountIdAndCreatedAtGreaterThanEqual(
                from.getId(), now.minus(window));
        if (recentCount >= threshold) {
            riskFlags.save(new TransferRiskFlag(transfer, from, RiskRule.RAPID_REPEAT,
                    "최근 " + window.toMinutes() + "분 안에 이체 " + recentCount
                            + "건 (기준 " + threshold + "건 이상)", now));
            flagged.add(RiskRule.RAPID_REPEAT);
        }
        return flagged;
    }

    /**
     * 수신 쪽이 중복 발송을 걸러낼 수 있게 eventId(이체 id 기반)를 payload에 넣는다.
     * 문자열 연결 대신 Jackson으로 직렬화해, 계좌번호에 따옴표 같은 문자가 있어도
     * payload JSON이 깨지지 않는다(ECC 감사 중요7).
     */
    private String payload(Transfer transfer, Account from, Account to) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("eventId", "transfer-completed-" + transfer.getId());
        body.put("type", "TRANSFER_COMPLETED");
        body.put("transferId", transfer.getId());
        body.put("fromAccountNumber", from.getAccountNumber());
        body.put("toAccountNumber", to.getAccountNumber());
        body.put("amount", transfer.getAmount());
        body.put("fromBalanceAfter", transfer.getFromBalanceAfter());
        body.put("toBalanceAfter", transfer.getToBalanceAfter());
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("알림 payload를 만들 수 없습니다.", e);
        }
    }
}
