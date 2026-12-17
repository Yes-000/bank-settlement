# 은행 정산 프로그램 (Bank Settlement)

하루치 거래를 모아 계좌별로 정산하는 배치 프로그램입니다.
핵심은 기능 개수가 아니라 **"두 번 실행해도, 중간에 실패해도, 돈이 두 번 나가거나 사라지지 않는다"**는 보장입니다.
잘못 정산했으면 지우는 게 아니라 **역분개(반대 분개)**로 되돌리고, 이체는 **양쪽이 함께 반영되거나 함께 보류**됩니다.

스타트업에서 정산 데이터의 중복 반영을 방지했던 경험을 은행 도메인으로 확장한 포트폴리오 프로젝트입니다.

## 무엇을 보장하나

| 보장 | 방법 |
|---|---|
| 같은 거래가 두 번 적재되지 않음 | `transactionKey` 유니크 제약 + 수집 시 기존 거래 반환 |
| 같은 정산 배치가 두 개 생기지 않음 | `settlementKey` 유니크 제약 |
| 정산을 두 번 실행해도 잔액은 한 번만 반영 | 완료 배치는 재실행 시 기존 결과 반환, 정산된 거래는 다시 처리하지 않음 |
| 같은 계좌가 한 배치에서 두 번 반영되지 않음 | `(batch_id, account_id)` 유니크 제약 |
| 한 계좌 실패가 전체를 막지 않음 | 처리 단위별 트랜잭션 + 반영 전 시뮬레이션. 실패 거래는 `PENDING`으로 남아 재처리 대상 |
| 이체는 양쪽이 함께 반영되거나 함께 보류됨 | `transferId`로 묶인 `TRANSFER_OUT`/`TRANSFER_IN` 쌍을 한 트랜잭션으로 처리. 상대 거래 미수집·금액 불일치면 통째로 보류 |
| 동시 실행 방지 | 배치 행 잠금(`select ... for update`)으로 상태 전이를 한 요청만 수행, 실행 중 재실행은 409. 8개 스레드 동시 실행 테스트로 검증 |
| 정산 취소 시 원래 기록이 남음 | 역분개: 원래 entry/거래를 지우지 않고 반대 금액 분개(`ReversalEntry`)를 새로 남겨 잔액 원복 |
| 역분개를 두 번 해도 한 번만 원복 | 배치 상태 `REVERSED` 확인 + 배치 행 잠금 + `original_entry_id` 유니크 제약 |
| 정산 결과가 맞는지 검증 가능 | 대사(reconciliation): entry 순액 vs 원거래 합계, 계좌별 순액, 잔액 변화량, 역분개 합계(원본+역분개=0)를 독립 재계산 |
| 누가 무엇을 했는지 추적 가능 | 계좌 개설·거래 수집·정산 생성/시작/완료/역분개 감사 로그 |

## 설계 결정과 이유

- **돈은 `long` 원 단위 정수.** 부동소수점 오차가 돈에 닿지 않게 하고, 합산은 `Math.addExact`로 오버플로를 예외로 드러냅니다.
- **상태 머신.** 배치: `READY → RUNNING → COMPLETED | PARTIALLY_FAILED → RUNNING(재처리)`, `COMPLETED → REVERSED(역분개, 종료 상태)`. 거래: `PENDING → SETTLED` 한 방향만 허용하고, 이미 정산된 거래를 다시 정산하려 하면 예외를 던집니다.
- **처리 단위와 트랜잭션 경계.** 전체를 한 트랜잭션으로 묶으면 한 계좌의 잔액 부족이 수만 계좌 정산을 롤백합니다. 그래서 단독 거래는 계좌 단위, 이체는 쌍 단위로 나누고, 반영 전에 잔액을 시뮬레이션해 부족한 단위만 보류합니다. 단독 거래는 처리량을 재본 뒤 100계좌 청크로 묶어 커밋하되, 청크 안에서도 계좌별 시뮬레이션으로 실패 격리를 유지합니다(DB 오류 시 롤백 범위가 청크 단위가 되는 트레이드오프는 감수).
- **이체 원자성.** 이체 쌍은 두 계좌를 한 트랜잭션에서 잠그고 함께 반영합니다. 보내는 쪽이 부족하면 받는 쪽도 반영되지 않고, 상대 거래가 같은 영업일에 수집되지 않았거나 금액이 다르면 한쪽만 정산하지 않고 보류합니다. 처리 순서는 단독 거래 먼저, 이체 나중입니다. 같은 날 입금이 먼저 반영돼야 그 돈으로 나가는 이체가 보류되지 않기 때문입니다. `transferId` 없는 이체 거래는 하위호환을 위해 단독 거래로 취급합니다.
- **역분개는 삭제가 아니라 반대 분개.** 원래 entry와 거래는 그대로 두고 반대 금액 분개를 남깁니다. "무엇이 일어났고 왜 되돌렸는지"가 기록에 남아야 하기 때문입니다. 대상은 `COMPLETED` 배치만이고(부분 실패는 재처리 완료 후 취소), 역분개 전체가 한 트랜잭션이라 정산 이후 돈이 빠져나가 어느 한 계좌라도 원복 시 음수가 되면 부분 역분개 없이 전체를 거부합니다(409). 잔액을 확보한 뒤 재시도하면 됩니다. 역분개 사유는 필수 입력입니다.
- **entry 순액은 "실제 반영된 누적값".** 한 계좌가 단독 단위와 이체 단위에 걸쳐 정산되고 일부만 실패할 수 있어서, 실패한 시도의 금액은 entry 순액에 넣지 않습니다. 그래야 부분 실패 상태에서도 entry 순액과 정산 완료 거래 합계가 대사상 맞습니다.
- **상태 전이는 짧은 트랜잭션으로 분리(`BatchClaimer`).** 행 잠금을 정산 내내 잡지 않고, `RUNNING` 전이 순간만 잠급니다. 두 번째 실행 요청은 잠금 해제 후 `RUNNING`을 보고 409로 거부됩니다.
- **계좌 잠금은 항상 id 오름차순.** 이체 쌍, 청크, 역분개 모두 같은 순서를 써서 교착(deadlock)을 피합니다.
- **실패를 숨기지 않음.** 잔액 부족 계좌는 entry에 실패 사유와 함께 기록되고 배치는 `PARTIALLY_FAILED`가 됩니다. 성공한 것처럼 보이게 만들지 않습니다.
- **대사는 정산 코드와 독립적으로 재계산.** 정산 로직의 버그를 같은 로직으로 검증하면 못 잡으므로, 원거래 테이블에서 다시 합산해 entry와 비교합니다. 역분개 후에도 원본 대사는 그대로 성립하고, 역분개 합계가 원본의 반대인지 추가로 검증합니다.

## 처리량 측정

`SettlementThroughputTest`가 계좌 10,000개 × 계좌당 거래 10건 = **100,000건**을 정산하는 시간을 잽니다.
수집(적재)은 제외하고 정산 실행(`execute`)만 측정하며, 데이터 준비는 JDBC 배치 삽입으로 합니다.
작은 배치로 워밍업한 뒤 측정합니다.

| 측정 | 결과 |
|---|---|
| 환경 | H2 인메모리(테스트 DB), Temurin JDK 21, 4 vCPU(AMD EPYC), 단일 스레드 순차 처리 |
| 100,000건 정산 (3회) | 16.3초 / 16.5초 / 16.9초, 약 **6,000건/초** |
| 개선 전 (계좌마다 트랜잭션+쿼리) | 33.1~33.6초, 약 3,000건/초 |

처음에는 계좌마다 DB 트랜잭션을 여닫고 계좌 잠금/entry 조회를 계좌마다 쿼리해서 약 3,000건/초였습니다.
단독 거래를 100계좌 청크로 묶고 잠금/entry 조회를 일괄 쿼리로 바꾼 뒤 약 2배가 됐습니다.
단, 이 숫자는 **H2 인메모리 기준**이라 운영 PostgreSQL 수치로 읽으면 안 됩니다.
네트워크 왕복이 있는 실제 DB에서는 청크/일괄 쿼리의 효과가 더 클 것으로 보지만, 측정하지 않은 것은 주장하지 않습니다.
다음 병목은 실행 시작 시 PENDING 거래 전체를 엔티티로 읽는 부분이라, 그다음 단계는 커서 기반 스트리밍 조회입니다.

```bash
./mvnw test -Dtest=SettlementThroughputTest
# 규모 변경: -Dbenchmark.accounts=1000 -Dbenchmark.txPerAccount=10
```

## 구조

```
src/main/java/com/banksettlement/
├── domain/          # 엔티티와 규칙 (Account, Transaction, SettlementBatch, SettlementEntry, ReversalEntry, AuditLog)
├── application/     # 유스케이스 (수집, 정산 실행, 처리 단위/청크, 역분개, 대사)
├── infrastructure/  # Spring Data JPA 리포지토리
└── api/             # REST 컨트롤러, DTO, 예외 처리
```

## 실행 방법

### 테스트 (DB 불필요, H2 사용)

```bash
./mvnw test
```

### 실제 실행 (PostgreSQL)

```bash
docker compose up -d        # PostgreSQL 16
./mvnw spring-boot:run         # http://localhost:8080
```

접속 정보는 환경변수로 바꿀 수 있습니다: `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `PORT`.

### API 예시

```bash
# 계좌 개설
curl -X POST localhost:8080/api/accounts -H 'Content-Type: application/json' \
  -d '{"accountNumber":"110-222-333","ownerName":"김토스","openingBalance":200000,"actor":"operator"}'

# 거래 수집 (같은 transactionKey로 다시 보내도 한 건만 적재)
curl -X POST localhost:8080/api/transactions -H 'Content-Type: application/json' \
  -d '{"transactionKey":"tx-1","accountId":1,"type":"DEPOSIT","amount":30000,"businessDate":"2026-12-17","actor":"operator"}'

# 이체 쌍 수집 (같은 transferId로 묶으면 둘 다 반영되거나 둘 다 보류)
curl -X POST localhost:8080/api/transactions -H 'Content-Type: application/json' \
  -d '{"transactionKey":"tx-out","accountId":1,"type":"TRANSFER_OUT","amount":30000,"businessDate":"2026-12-17","transferId":"tr-1","actor":"operator"}'
curl -X POST localhost:8080/api/transactions -H 'Content-Type: application/json' \
  -d '{"transactionKey":"tx-in","accountId":2,"type":"TRANSFER_IN","amount":30000,"businessDate":"2026-12-17","transferId":"tr-1","actor":"operator"}'

# 정산 배치 생성 → 실행 (두 번 실행해도 결과 동일)
curl -X POST localhost:8080/api/settlements -H 'Content-Type: application/json' \
  -d '{"settlementKey":"2026-12-17-DAILY","businessDate":"2026-12-17","actor":"operator"}'
curl -X POST localhost:8080/api/settlements/1/execute -H 'Content-Type: application/json' \
  -d '{"actor":"operator"}'

# 역분개 (정산 취소. 두 번 호출해도 한 번만 원복, 사유 필수)
curl -X POST localhost:8080/api/settlements/1/reverse -H 'Content-Type: application/json' \
  -d '{"actor":"operator","reason":"영업일 착오"}'

# 대사 검증
curl localhost:8080/api/settlements/1/reconciliation

# 감사 로그
curl localhost:8080/api/audit-logs
```

거래 유형: `DEPOSIT`(입금), `WITHDRAWAL`(출금), `TRANSFER_IN`(이체 입금), `TRANSFER_OUT`(이체 출금).

## 테스트 (23개)

- 실행 멱등성: 정산 2회 실행 시 잔액 1회만 반영
- 수집/생성 멱등성: 같은 키 중복 요청 시 1건만 존재
- 부분 실패 후 재처리: 잔액 부족 계좌만 실패하고, 입금 후 재실행하면 실패분만 반영되며 성공 계좌는 중복 반영되지 않음
- 이체 원자성: 쌍 동시 반영, 보내는 쪽 부족 시 받는 쪽도 보류, 상대 거래 미수집/금액 불일치 시 통째로 보류 후 재처리
- 역분개: 잔액 원복 + 원본 기록 보존, 두 번 취소해도 1회만 원복, 잔액이 빠져나간 뒤에는 전체 거부 후 재시도 성공, 부분 실패 배치 취소 거부, 역분개 후 재실행 거부
- 동시성: 같은 배치를 8개 스레드가 동시에 실행해도 잔액 1회만 반영, 4개 스레드 동시 역분개도 1회만 원복
- 대사 불일치 탐지: entry를 DB에서 직접 오염시키면 불일치 계좌를 특정. 부분 실패/역분개 상태에서도 대사 성립
- 처리량: 계좌 10,000개 × 거래 10건 = 100,000건 정산 시간 측정과 합계 검증
- 금액 검증, 감사 로그, API 전체 흐름(이체→정산→역분개 포함)과 오류 응답(400/404)

## 면접 talking points

1. **멱등성을 어디서 보장했나** — 애플리케이션 체크만으로는 동시 요청 경합을 못 막으므로, 최종 방어선은 DB 유니크 제약(`transactionKey`, `settlementKey`, `(batch, account)`, 역분개의 `original_entry_id`)에 두고 애플리케이션은 기존 결과를 돌려주는 방식으로 설계했습니다. 동시 실행/동시 역분개 테스트로 경합 상황까지 검증했습니다.
2. **왜 처리 단위를 나눴나** — 전체 롤백 vs 부분 실패 격리의 트레이드오프. 은행 정산은 "전부 아니면 전무"보다 "성공분 확정 + 실패분 재처리"가 운영에 맞다고 판단했습니다. 다만 이체 쌍만큼은 원자성이 우선이라 두 계좌를 한 단위로 묶었습니다.
3. **동시 실행을 어떻게 막았나** — 분산 락 없이 DB 행 잠금으로 상태 전이만 직렬화했습니다. 단일 DB에서는 이걸로 충분하고, 다중 인스턴스에서도 DB가 공유되므로 동작합니다. 계좌 잠금은 항상 id 오름차순이라 교착이 없습니다.
4. **정산을 취소하면 기록을 지우나** — 지우지 않습니다. 반대 분개를 남기는 역분개 방식이라 원본과 취소 사유가 모두 남고, 대사에서도 원본+역분개=0을 검증합니다. 이미 돈이 빠져나가 원복이 불가능하면 부분 취소 없이 전체를 거부합니다.
5. **대사를 왜 따로 뒀나** — 정산이 "성공했다"는 상태값과 실제 금액이 맞는지는 별개 문제입니다. 원거래에서 독립 재계산해야 로직 버그와 데이터 오염을 잡을 수 있습니다.
6. **처리량은 어떻게 개선했나** — 100,000건을 재보니 처음엔 약 3,000건/초였고, 병목은 계산이 아니라 계좌마다 여닫는 트랜잭션과 쿼리였습니다. 청크 커밋 + 일괄 잠금/조회로 약 6,000건/초(H2 인메모리 기준)까지 올렸고, 실패 격리가 유지되는지는 기존 테스트로 확인했습니다.
7. **아직 안 한 것(정직하게)** — 병렬 처리, 영업일 캘린더, 인증/권한, 실제 코어뱅킹 연동, `RUNNING` 상태로 죽은 배치의 복구(타임아웃 후 재개)는 범위 밖입니다. 다음 단계라면 PENDING 조회 스트리밍과 RUNNING 복구부터 붙이겠습니다.
