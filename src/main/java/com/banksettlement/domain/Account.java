package com.banksettlement.domain;
import jakarta.persistence.*;
@Entity @Table(name = "accounts")
public class Account {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(nullable = false, unique = true, length = 30) private String accountNumber;
    @Column(nullable = false, length = 50) private String ownerName;
    /** 잔액은 원 단위 정수(long). 부동소수점은 돈 계산에 쓰지 않는다. */
    @Column(nullable = false) private long balance;
    @Version private long version;
    protected Account() {}
    public Account(String accountNumber, String ownerName, long openingBalance) {
        if (openingBalance < 0) throw new IllegalArgumentException("개설 잔액은 음수일 수 없습니다.");
        this.accountNumber = accountNumber; this.ownerName = ownerName; this.balance = openingBalance;
    }
    public void applyNet(long netAmount) {
        long next = Math.addExact(balance, netAmount);
        if (next < 0) throw new InsufficientBalanceException(accountNumber, balance, netAmount);
        this.balance = next;
    }
    public Long getId() { return id; }
    public String getAccountNumber() { return accountNumber; }
    public String getOwnerName() { return ownerName; }
    public long getBalance() { return balance; }
}
