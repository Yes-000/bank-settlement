-- 거래내역 표시용 상대 이름·메모.
-- 수집 거래(급여/카드/월세 등)는 상대 계좌 FK가 없어 이름과 적요를 거래 행에 남긴다.
-- 실시간 이체도 상대 계좌 이름과 송금 메모를 같은 컬럼에 기록해 내역 조회를 한 경로로 유지한다.
alter table transactions add column counterparty_name varchar(100);
alter table transactions add column memo varchar(200);
