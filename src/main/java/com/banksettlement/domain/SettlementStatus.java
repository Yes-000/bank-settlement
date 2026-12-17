package com.banksettlement.domain;
/** 정산 배치 상태 머신: READY -> RUNNING -> COMPLETED | PARTIALLY_FAILED -> RUNNING(재처리) */
public enum SettlementStatus { READY, RUNNING, COMPLETED, PARTIALLY_FAILED }
