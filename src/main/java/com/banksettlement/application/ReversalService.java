package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
/**
 * 역분개(정산 취소).
 *
 * 원래 entry와 거래 기록은 지우지도, 고치지도 않는다. 원래 순액의 반대 금액을
 * ReversalEntry로 새로 남기고 잔액을 원복한 뒤 배치 상태를 REVERSED로 바꾼다.
 * 그래서 "정산이 있었고, 이런 이유로 되돌렸다"가 기록에 그대로 남는다.
 *
 * - 대상은 COMPLETED 배치만이다. PARTIALLY_FAILED는 재처리를 마친 뒤에 취소할 수 있다.
 * - 이미 REVERSED인 배치를 다시 취소하면 아무것도 바꾸지 않고 기존 결과를 돌려준다(멱등성).
 *   배치 행 잠금이 동시 취소 요청을 직렬화하고, original_entry_id 유니크가 최종 방어선이다.
 * - 역분개 전체가 한 DB 트랜잭션이다. 정산 이후 돈이 빠져나가 어느 한 계좌라도
 *   원복하면 잔액이 음수가 되는 상황이면 부분 역분개 없이 전체를 거부한다.
 *   (역분개는 예외적 운영 행위라, 부분 실패 격리보다 전체 원자성을 택했다.)
 * - 계좌 잠금은 id 오름차순 일괄 잠금(IN 상한 단위 분할)으로 잡는다.
 * - 거부 사유에는 계좌번호·잔액·금액을 넣지 않는다(에러 응답으로 새지 않게).
 */
@Service
public class ReversalService {
    private final SettlementBatchRepository batches; private final SettlementEntryRepository entries;
    private final ReversalEntryRepository reversals; private final AccountRepository accounts;
    private final AuditLogRepository auditLogs;
    private final Clock clock;
    public ReversalService(SettlementBatchRepository batches, SettlementEntryRepository entries,
                           ReversalEntryRepository reversals, AccountRepository accounts,
                           AuditLogRepository auditLogs, Clock clock) {
        this.batches = batches; this.entries = entries; this.reversals = reversals;
        this.accounts = accounts; this.auditLogs = auditLogs; this.clock = clock;
    }

    @Transactional
    public SettlementBatch reverse(Long batchId, String actor, String reason) {
        SettlementBatch batch = batches.findByIdForUpdate(batchId)
                .orElseThrow(() -> new NotFoundException("정산 배치를 찾을 수 없습니다: " + batchId));
        if (batch.isReversed()) return batch; // 두 번 취소해도 한 번만 원복된다
        if (!batch.isCompleted())
            throw new IllegalStateException("완료된 정산만 역분개할 수 있습니다. 현재 상태: " + batch.getStatus());

        List<SettlementEntry> originals = entries.findByBatchIdOrderByAccountIdAsc(batchId);
        // 계좌 id 오름차순 일괄 잠금(정산 처리와 같은 순서라 교착이 없다)
        List<Long> accountIds = originals.stream().map(e -> e.getAccount().getId())
                .distinct().sorted().toList();
        Map<Long, Account> locked = new LinkedHashMap<>();
        for (List<Long> slice : AccountSettlementProcessor.slices(accountIds))
            accounts.findAllByIdForUpdate(slice).forEach(a -> locked.put(a.getId(), a));

        // 반영 전에 전 계좌를 시뮬레이션한다. 하나라도 음수가 되면 전체를 거부한다.
        for (SettlementEntry entry : originals) {
            Account account = locked.get(entry.getAccount().getId());
            long reversalNet = Math.negateExact(entry.getNetAmount());
            boolean wouldGoNegative;
            try {
                wouldGoNegative = Math.addExact(account.getBalance(), reversalNet) < 0;
            } catch (ArithmeticException overflow) {
                wouldGoNegative = reversalNet < 0;
            }
            if (wouldGoNegative)
                throw new ReversalRejectedException(
                        "잔액 부족으로 역분개할 수 없습니다. 잔액을 확보한 뒤 다시 시도하세요.");
        }

        long reversalTotal = 0;
        for (SettlementEntry entry : originals) {
            Account account = locked.get(entry.getAccount().getId());
            long reversalNet = Math.negateExact(entry.getNetAmount());
            long before = account.getBalance();
            account.applyNet(reversalNet);
            reversals.save(new ReversalEntry(batch, entry, account, reversalNet,
                    before, account.getBalance(), actor, reason));
            reversalTotal = Math.addExact(reversalTotal, reversalNet);
        }
        Instant now = clock.instant();
        batch.markReversed(actor, reason, now);
        auditLogs.save(new AuditLog(actor, "SETTLEMENT_REVERSED", "SETTLEMENT", batch.getSettlementKey(),
                "역분개 순액 합계 " + reversalTotal + "원, 사유: " + reason, now));
        return batch;
    }
}
