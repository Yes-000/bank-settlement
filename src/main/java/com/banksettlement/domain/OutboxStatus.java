package com.banksettlement.domain;

/**
 * 아웃박스 이벤트 상태.
 * PENDING → SENDING(워커가 선점) → SENT. 발송 실패 시 PENDING으로 돌아가 재시도하고,
 * 시도 횟수가 한도를 넘으면 FAILED로 보존된다(지우지 않는다).
 */
public enum OutboxStatus { PENDING, SENDING, SENT, FAILED }
