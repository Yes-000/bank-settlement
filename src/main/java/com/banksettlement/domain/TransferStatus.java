package com.banksettlement.domain;

/** 실시간 이체 상태. 잔액 반영과 같은 트랜잭션에서 기록되므로 완료 상태만 존재한다. */
public enum TransferStatus { COMPLETED }
