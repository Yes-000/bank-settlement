package com.banksettlement;
import com.banksettlement.application.*;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;

/** 새 기능 테스트들의 공통 준비: 테이블 정리와 계좌/거래 생성 헬퍼 */
abstract class SettlementTestSupport {
    @Autowired AccountService accountService;
    @Autowired TransactionService transactionService;
    @Autowired SettlementService settlementService;
    @Autowired ReconciliationService reconciliationService;
    @Autowired TransactionRepository transactions;
    @Autowired AccountRepository accountRepo;
    @Autowired SettlementBatchRepository batchRepo;
    @Autowired SettlementEntryRepository entryRepo;
    @Autowired ReversalEntryRepository reversalRepo;
    @Autowired AuditLogRepository auditLogs;
    @Autowired TransferService transferService;
    @Autowired TransferRepository transferRepo;
    @Autowired OutboxEventRepository outboxRepo;
    @Autowired TransferRiskFlagRepository riskFlagRepo;

    static final LocalDate DAY = LocalDate.of(2026, 12, 17);
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final AtomicInteger ACCOUNT_SEQUENCE = new AtomicInteger();
    String suffix;

    @BeforeEach void setUp() {
        suffix = "-" + SEQUENCE.incrementAndGet();
        riskFlagRepo.deleteAll(); outboxRepo.deleteAll(); reversalRepo.deleteAll(); entryRepo.deleteAll();
        transactions.deleteAll(); transferRepo.deleteAll(); batchRepo.deleteAll();
        auditLogs.deleteAll(); accountRepo.deleteAll();
    }

    Account open(long balance) {
        // nanoTime 모듈러는 충돌할 수 있어 전역 시퀀스로 계좌번호를 유일하게 만든다.
        return accountService.open("220-333" + suffix + "-" + ACCOUNT_SEQUENCE.incrementAndGet(),
                "홍길동", balance, "tester");
    }
    void collect(String key, Account account, TransactionType type, long amount) {
        transactionService.collect(key + suffix, account.getId(), type, amount, DAY, "tester");
    }
    void collectTransfer(String key, Account account, TransactionType type, long amount, String transferId) {
        transactionService.collect(key + suffix, account.getId(), type, amount, DAY, transferId + suffix, "tester");
    }
    long balanceOf(Account account) { return accountService.get(account.getId()).getBalance(); }
    TransactionStatus statusOf(String key) {
        return transactions.findByTransactionKey(key + suffix).orElseThrow().getStatus();
    }
}
