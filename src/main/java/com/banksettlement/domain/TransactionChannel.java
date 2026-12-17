package com.banksettlement.domain;

/**
 * 거래가 잔액에 반영되는 경로.
 * COLLECTED: 수집돼서 밤 정산 배치가 반영한다(PENDING → SETTLED).
 * REALTIME: 실시간 이체로 즉시 반영되고 처음부터 SETTLED로 기록된다.
 * 배치는 PENDING만 처리하므로 실시간 반영분이 이중 반영되지 않는다.
 */
public enum TransactionChannel { COLLECTED, REALTIME }
