package com.banksettlement.application;
import com.banksettlement.domain.*;
import com.banksettlement.infrastructure.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
@Service
public class AccountService {
    private final AccountRepository accounts; private final AuditLogRepository auditLogs;
    public AccountService(AccountRepository accounts, AuditLogRepository auditLogs) {
        this.accounts = accounts; this.auditLogs = auditLogs;
    }
    @Transactional
    public Account open(String accountNumber, String ownerName, long openingBalance, String actor) {
        if (accounts.findByAccountNumber(accountNumber).isPresent())
            throw new IllegalArgumentException("이미 존재하는 계좌번호입니다: " + accountNumber);
        Account account = accounts.save(new Account(accountNumber, ownerName, openingBalance));
        auditLogs.save(new AuditLog(actor, "ACCOUNT_OPENED", "ACCOUNT", accountNumber, "개설 잔액 " + openingBalance + "원"));
        return account;
    }
    @Transactional(readOnly = true)
    public java.util.List<Account> list() {
        return accounts.findAllByOrderByIdAsc();
    }
    @Transactional(readOnly = true)
    public Account get(Long id) {
        return accounts.findById(id).orElseThrow(() -> new NotFoundException("계좌를 찾을 수 없습니다: " + id));
    }
}
