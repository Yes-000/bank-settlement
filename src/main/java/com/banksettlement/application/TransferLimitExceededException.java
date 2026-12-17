package com.banksettlement.application;

/** 이체 한도 초과. 거부 사유와 남은 한도를 메시지에 담아 그대로 응답한다. */
public class TransferLimitExceededException extends RuntimeException {
    public TransferLimitExceededException(String message) { super(message); }
}
