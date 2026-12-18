package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
@Service
public class AccountService {
    /**
     * 개설 잔액 상한(100억원). 개설은 돈을 만드는 경로라 상한이 없으면
     * 임의 금액을 창조할 수 있다(ECC 감사 중요9). DTO 검증과 같은 값을 쓴다.
     */
    public static final long MAX_OPENING_BALANCE = 10_000_000_000L;

    private final AccountRepository accounts; private final AuditLogRepository auditLogs;
    public AccountService(AccountRepository accounts, AuditLogRepository auditLogs) {
        this.accounts = accounts; this.auditLogs = auditLogs;
    }
    @Transactional
    public Account open(String accountNumber, String ownerName, long openingBalance, String actor) {
        if (accountNumber == null || accountNumber.isBlank() || accountNumber.length() > 30)
            throw new IllegalArgumentException("계좌번호가 올바르지 않습니다.");
        if (ownerName == null || ownerName.isBlank() || ownerName.length() > 50)
            throw new IllegalArgumentException("예금주 이름이 올바르지 않습니다.");
        if (openingBalance < 0 || openingBalance > MAX_OPENING_BALANCE)
            throw new IllegalArgumentException("개설 잔액이 허용 범위를 벗어났습니다.");
        // 중복 계좌번호는 사전 조회로 구분해 알려주지 않는다(존재 오라클 완화).
        // 유니크 제약이 최종 방어선이고, 위반은 전역 핸들러가 일반화된 409로 응답한다.
        // saveAndFlush로 위반을 커밋 시점이 아니라 여기서 드러낸다.
        Account account = accounts.saveAndFlush(new Account(accountNumber, ownerName, openingBalance));
        auditLogs.save(new AuditLog(actor, "ACCOUNT_OPENED", "ACCOUNT", accountNumber, "개설 잔액 " + openingBalance + "원"));
        return account;
    }
    @Transactional(readOnly = true)
    /** DB 페이지네이션으로 읽는다. size는 1~100으로 클램프. */
    public List<Account> list(int page, int size) {
        int pageSize = Math.min(Math.max(size, 1), 100);
        return accounts.findAllByOrderByIdAsc(
                org.springframework.data.domain.PageRequest.of(Math.max(page, 0), pageSize));
    }
    @Transactional(readOnly = true)
    public Account get(Long id) {
        return accounts.findById(id).orElseThrow(() -> new NotFoundException("계좌를 찾을 수 없습니다: " + id));
    }
}
