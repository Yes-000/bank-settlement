package com.banksettlement.domain;
public class InsufficientBalanceException extends RuntimeException {
    public InsufficientBalanceException(String accountNumber, long balance, long netAmount) {
        super("잔액 부족: 계좌 " + accountNumber + ", 잔액 " + balance + "원, 정산 순액 " + netAmount + "원");
    }
}
