package com.banksettlement.application;
/**
 * 역분개를 지금 수행할 수 없을 때 던진다(예: 정산 이후 돈이 빠져나가 잔액이 부족한 경우).
 * 부분 역분개는 하지 않는다. 잔액을 확보한 뒤 다시 시도하면 된다.
 */
public class ReversalRejectedException extends RuntimeException {
    public ReversalRejectedException(String message) { super(message); }
}
