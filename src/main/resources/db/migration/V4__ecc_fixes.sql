-- ECC 감사(2026-12-18) 지적 수정: 실행 fencing 토큰, entry 누적 delta,
-- 아웃박스 lease 컬럼, CHECK 제약, FK 인덱스.
-- PostgreSQL(운영)과 H2 PostgreSQL 모드(테스트) 양쪽에서 동작하는 표준 SQL만 쓴다.

-- C2: claim 시 발급하는 실행 토큰. finish/heartbeat는 RUNNING + 토큰 일치 시에만 허용해
-- stale 실행이 역분개된 배치를 되살리지 못하게 한다(fencing).
alter table settlement_batches add column execution_token varchar(64);

-- 중요3: entry 잔액 구간(첫 반영 전 ~ 마지막 반영 후)은 실시간 이체가 끼면
-- 순액과 달라지는 게 정상이라 대사 기준으로 쓸 수 없다. 대신 처리 단위마다
-- 실제 잔액 변화량(after-before)을 누적한 값을 따로 기록해 대사한다.
alter table settlement_entries add column applied_delta bigint not null default 0;
-- 기존 행은 단위별 변화량이 없어 순액으로 백필한다(과거 구간 검사가 성립하던 행 기준).
update settlement_entries set applied_delta = net_amount;

-- 중요1(아웃박스 lease): 선점 시각/토큰. SENDING으로 고착된 이벤트를
-- lease 만료 후 회수할 수 있게 한다. 컬럼 이름은 아웃박스 담당과 합의된 claimed_at/claim_token.
alter table outbox_events add column claimed_at timestamp with time zone;
alter table outbox_events add column claim_token varchar(64);
-- lease 회수 스캔(status + claimed_at)용
create index idx_outbox_status_claimed on outbox_events (status, claimed_at);

-- CHECK 제약: 도메인이 이미 보장하는 불변식만 DB에도 건다.
-- (기존 데이터가 위반할 수 있는 제약은 넣지 않는다.)
alter table accounts add constraint ck_accounts_balance_non_negative check (balance >= 0);
alter table transactions add constraint ck_transactions_amount_positive check (amount > 0);
alter table transfers add constraint ck_transfers_amount_positive check (amount > 0);
alter table transfers add constraint ck_transfers_from_balance_non_negative check (from_balance_after >= 0);
alter table transfers add constraint ck_transfers_to_balance_non_negative check (to_balance_after >= 0);
alter table settlement_batches add constraint ck_batches_settled_count_non_negative check (settled_transaction_count >= 0);
alter table settlement_batches add constraint ck_batches_failed_count_non_negative check (failed_account_count >= 0);
alter table settlement_batches add constraint ck_batches_recovery_count_non_negative check (recovery_count >= 0);
alter table settlement_entries add constraint ck_entries_tx_count_non_negative check (transaction_count >= 0);
alter table settlement_entries add constraint ck_entries_failure_count_non_negative check (failure_count >= 0);
alter table settlement_entries add constraint ck_entries_balance_before_non_negative check (balance_before >= 0);
alter table settlement_entries add constraint ck_entries_balance_after_non_negative check (balance_after >= 0);
alter table reversal_entries add constraint ck_reversal_balance_before_non_negative check (balance_before >= 0);
alter table reversal_entries add constraint ck_reversal_balance_after_non_negative check (balance_after >= 0);
alter table outbox_events add constraint ck_outbox_attempt_count_non_negative check (attempt_count >= 0);

-- FK 인덱스: 조인/삭제/대사 조회가 타는 FK 컬럼들.
create index idx_tx_settlement_batch on transactions (settlement_batch_id);
create index idx_tx_counterparty_account on transactions (counterparty_account_id);
create index idx_entry_account on settlement_entries (account_id);
create index idx_reversal_batch on reversal_entries (batch_id);
create index idx_reversal_account on reversal_entries (account_id);
create index idx_risk_flag_transfer on transfer_risk_flags (transfer_id);
create index idx_transfer_to_account on transfers (to_account_id);
