package com.banksettlement.domain;

/** 이상거래 탐지 규칙. 플래그는 차단이 아니라 기록이다. */
public enum RiskRule {
    /** 설정 금액 이상 고액 이체 */
    HIGH_AMOUNT,
    /** 짧은 시간 안에 반복되는 이체 */
    RAPID_REPEAT
}
