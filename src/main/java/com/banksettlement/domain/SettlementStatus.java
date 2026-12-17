package com.banksettlement.domain;
/**
 * 정산 배치 상태 머신:
 * READY -> RUNNING -> COMPLETED | PARTIALLY_FAILED -> RUNNING(재처리)
 * COMPLETED -> REVERSED(역분개, 종료 상태. 다시 실행하거나 다시 역분개할 수 없다)
 */
public enum SettlementStatus { READY, RUNNING, COMPLETED, PARTIALLY_FAILED, REVERSED }
