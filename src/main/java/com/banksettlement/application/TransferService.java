package com.banksettlement.application;
import com.banksettlement.config.TransferProperties;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;

/**
 * 실시간 이체 진입점.
 *
 * 검증(금액/같은 계좌/키 형식)은 트랜잭션 밖에서 먼저 하고,
 * 실제 실행은 TransferExecutor의 단일 트랜잭션에 맡긴다.
 * 같은 멱등성 키를 서로 다른 계좌 쌍이 동시에 쓰면 계좌 잠금으로 직렬화되지 않으므로
 * DB 유니크 제약이 최종 방어선이 되고, 위반 시 기존 이체를 다시 읽어 판정한다.
 */
@Service
public class TransferService {
    /** 이체 1건 금액 상한(100억원). 상품 한도(1회/1일)와 별개의 입력 sanity 상한이다. */
    public static final long MAX_AMOUNT = 10_000_000_000L;

    private final TransferExecutor executor;
    private final TransferRepository transfers;
    private final TransactionRepository transactions;
    private final AccountRepository accounts;
    private final TransferRiskFlagRepository riskFlags;
    private final TransferProperties properties;
    private final Clock clock;

    public TransferService(TransferExecutor executor, TransferRepository transfers,
                           TransactionRepository transactions, AccountRepository accounts,
                           TransferRiskFlagRepository riskFlags,
                           TransferProperties properties, Clock clock) {
        this.executor = executor; this.transfers = transfers; this.transactions = transactions;
        this.accounts = accounts; this.riskFlags = riskFlags;
        this.properties = properties; this.clock = clock;
    }

    public record LimitStatus(Long accountId, long perTransactionLimit, long dailyLimit,
                              long usedToday, long remainingToday, LocalDate date) {}

    /** 화면의 오늘 한도 표시용. 한도 판정과 같은 기준(달력 날짜, Asia/Seoul)으로 합산한다. */
    @Transactional(readOnly = true)
    public LimitStatus limitStatus(Long accountId) {
        if (!accounts.existsById(accountId))
            throw new NotFoundException("계좌를 찾을 수 없습니다: " + accountId);
        LocalDate today = LocalDate.ofInstant(clock.instant(), TransferExecutor.ZONE);
        long daily = properties.limits().daily();
        long used = transfers.sumAmountByFromAccountAndTransferDate(accountId, today);
        return new LimitStatus(accountId, properties.limits().perTransaction(), daily,
                used, Math.max(0, daily - used), today);
    }

    public TransferExecutor.Result transfer(String idempotencyKey, Long fromAccountId, Long toAccountId,
                                            long amount, String actor, String memo) {
        if (idempotencyKey == null || idempotencyKey.isBlank())
            throw new IllegalArgumentException("멱등성 키(Idempotency-Key)가 필요합니다.");
        if (idempotencyKey.length() > 64)
            throw new IllegalArgumentException("멱등성 키는 64자 이하여야 합니다.");
        if (fromAccountId == null || toAccountId == null)
            throw new IllegalArgumentException("보내는 계좌와 받는 계좌가 필요합니다.");
        if (fromAccountId.equals(toAccountId))
            throw new IllegalArgumentException("같은 계좌로는 이체할 수 없습니다.");
        if (amount <= 0)
            throw new IllegalArgumentException("이체 금액은 1원 이상이어야 합니다.");
        if (amount > MAX_AMOUNT)
            throw new IllegalArgumentException("이체 금액이 허용 범위를 벗어났습니다.");
        if (memo != null && memo.length() > 200)
            throw new IllegalArgumentException("메모가 너무 깁니다.");
        try {
            return executor.execute(idempotencyKey, fromAccountId, toAccountId, amount, actor, memo);
        } catch (DataIntegrityViolationException e) {
            // 동시 요청이 먼저 커밋한 경우. 기존 이체가 있으면 그 결과로 판정하고,
            // 없으면 진짜 무결성 오류이므로 그대로 던진다(전역 핸들러가 409로 응답).
            Transfer existing = transfers.findByIdempotencyKey(idempotencyKey).orElseThrow(() -> e);
            if (!existing.matches(fromAccountId, toAccountId, amount))
                throw new IdempotencyConflictException(idempotencyKey);
            List<RiskRule> flagged = riskFlags.findByTransferIdOrderByIdAsc(existing.getId()).stream()
                    .map(TransferRiskFlag::getRule).toList();
            return new TransferExecutor.Result(existing, true, flagged);
        }
    }

    public record HistoryPage(List<Transaction> items, Long nextCursor, boolean hasMore) {}

    /**
     * 거래내역 커서 페이지네이션(최신순).
     * cursor는 직전 페이지 마지막 거래 id다. size+1건을 읽어 다음 페이지 존재를 판정한다.
     */
    @Transactional(readOnly = true)
    public HistoryPage history(Long accountId, Long cursor, int size) {
        if (!accounts.existsById(accountId))
            throw new NotFoundException("계좌를 찾을 수 없습니다: " + accountId);
        int pageSize = Math.min(Math.max(size, 1), 100);
        List<Transaction> rows = transactions.findHistory(accountId, cursor, PageRequest.of(0, pageSize + 1));
        boolean hasMore = rows.size() > pageSize;
        List<Transaction> items = hasMore ? rows.subList(0, pageSize) : rows;
        Long nextCursor = hasMore ? items.get(items.size() - 1).getId() : null;
        return new HistoryPage(items, nextCursor, hasMore);
    }

    /** 이상거래 플래그 조회(최신순). accountId가 있으면 그 계좌만 본다. */
    @Transactional(readOnly = true)
    public List<TransferRiskFlag> riskFlags(Long accountId, int size) {
        int pageSize = Math.min(Math.max(size, 1), 100);
        return accountId == null
                ? riskFlags.findRecent(PageRequest.of(0, pageSize))
                : riskFlags.findRecentByAccountId(accountId, PageRequest.of(0, pageSize));
    }
}
