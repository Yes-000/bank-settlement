package com.banksettlement.application;

/**
 * 같은 멱등성 키를 다른 내용(계좌/금액)으로 재사용한 경우.
 * 기존 결과를 돌려주면 안 되므로 409로 거부한다.
 */
public class IdempotencyConflictException extends RuntimeException {
    public IdempotencyConflictException(String idempotencyKey) {
        super("이미 사용된 멱등성 키입니다. 다른 이체에는 새 키를 사용하세요: " + idempotencyKey);
    }
}
