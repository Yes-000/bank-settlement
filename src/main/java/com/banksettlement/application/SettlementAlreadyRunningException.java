package com.banksettlement.application;
public class SettlementAlreadyRunningException extends RuntimeException {
    public SettlementAlreadyRunningException(String key) { super("이미 실행 중인 정산입니다: " + key); }
}
