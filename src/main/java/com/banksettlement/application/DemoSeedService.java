package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.List;

/**
 * 화면 데모용 시드. 자동 실행되지 않고 POST /api/demo/seed를 눌렀을 때만 돈다.
 * 계좌번호/거래 키/정산 키가 고정이라 여러 번 눌러도 같은 상태를 돌려준다(멱등).
 * 내역은 가짜로 그리지 않는다: 거래를 실제로 수집하고 정산 배치를 실제로 실행해서 만든다.
 *
 * 보안(ECC 감사 C3): demo 프로필에서만, 관리자 토큰(AdminAuthFilter 확인) + confirm=true 일 때만 실행한다.
 * 시드는 그날 정산을 실행해 그날 PENDING 전체가 정산될 수 있으므로 명시 확인 없이는 거부한다.
 */
@Service
public class DemoSeedService {
    public static final String MY_ACCOUNT_NUMBER = "1000-0001-0001";
    private static final String ACTOR = "demo-seed";

    private final AccountRepository accounts;
    private final AccountService accountService;
    private final TransactionService transactionService;
    private final SettlementService settlementService;
    private final Clock clock;
    private final Environment environment;

    public DemoSeedService(AccountRepository accounts, AccountService accountService,
                           TransactionService transactionService, SettlementService settlementService,
                           Clock clock, Environment environment) {
        this.accounts = accounts; this.accountService = accountService;
        this.transactionService = transactionService; this.settlementService = settlementService;
        this.clock = clock; this.environment = environment;
    }

    public record SeedResult(boolean alreadySeeded, Long myAccountId, Long settlementId,
                             List<Account> accounts) {}

    public SeedResult seed(boolean confirm) {
        if (!environment.acceptsProfiles(Profiles.of("demo")))
            throw new IllegalStateException("데모 시드는 demo 프로필에서만 실행할 수 있습니다.");
        if (!confirm)
            throw new IllegalArgumentException("데모 시드는 그날 정산까지 실행합니다. "
                    + "의도한 실행이면 confirm=true를 붙여 다시 호출하세요.");
        boolean already = accounts.findByAccountNumber(MY_ACCOUNT_NUMBER).isPresent();
        Account mine = openIfAbsent(MY_ACCOUNT_NUMBER, "데모 사용자", 0);
        openIfAbsent("1000-0002-0002", "김민준", 320_000);
        openIfAbsent("1000-0003-0003", "이서연", 540_000);
        openIfAbsent("1000-0004-0004", "박지훈", 128_000);

        LocalDate today = LocalDate.ofInstant(clock.instant(), TransferExecutor.ZONE);
        // 급여/카드/생활 거래를 수집하고 정산까지 실행해 홈 내역과 정산 카드를 실제 데이터로 채운다.
        collect("demo-tx-salary", mine, TransactionType.DEPOSIT, 2_270_000, today, "회사 급여", "12월 급여");
        collect("demo-tx-rent", mine, TransactionType.WITHDRAWAL, 650_000, today, "집주인", "월세");
        collect("demo-tx-card", mine, TransactionType.WITHDRAWAL, 84_500, today, "카드 결제", "생활비 카드");
        collect("demo-tx-market", mine, TransactionType.WITHDRAWAL, 62_300, today, "동네 마트", "장보기");
        collect("demo-tx-interest", mine, TransactionType.DEPOSIT, 1_240, today, "이자", "예금 이자");
        collect("demo-tx-transport", mine, TransactionType.WITHDRAWAL, 55_000, today, "교통카드", "정기 충전");
        collect("demo-tx-coffee", mine, TransactionType.WITHDRAWAL, 18_500, today, "카페", "커피");
        collect("demo-tx-refund", mine, TransactionType.DEPOSIT, 32_000, today, "쇼핑몰 환불", "주문 취소");
        collect("demo-tx-phone", mine, TransactionType.WITHDRAWAL, 48_900, today, "통신요금", "휴대폰 요금");
        collect("demo-tx-book", mine, TransactionType.WITHDRAWAL, 27_000, today, "서점", "책 구매");

        SettlementBatch batch = settlementService.create("DEMO-" + today, today, ACTOR);
        settlementService.execute(batch.getId(), ACTOR);
        var all = accountService.list(0, 100);
        return new SeedResult(already, mine.getId(), batch.getId(),
                all.subList(0, Math.min(100, all.size())));
    }

    private Account openIfAbsent(String number, String owner, long openingBalance) {
        return accounts.findByAccountNumber(number)
                .orElseGet(() -> accountService.open(number, owner, openingBalance, ACTOR));
    }

    private void collect(String key, Account account, TransactionType type, long amount, LocalDate date,
                         String counterpartyName, String memo) {
        transactionService.collect(key, account.getId(), type, amount, date, null, ACTOR,
                counterpartyName, memo);
    }
}
