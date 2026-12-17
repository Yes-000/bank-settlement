package com.banksettlement.domain;
public enum TransactionType {
    DEPOSIT(1), TRANSFER_IN(1), WITHDRAWAL(-1), TRANSFER_OUT(-1);
    private final int sign;
    TransactionType(int sign) { this.sign = sign; }
    public long signedAmount(long amount) { return sign * amount; }
}
