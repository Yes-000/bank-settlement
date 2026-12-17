# 은행 정산 프로그램 (Bank Settlement)

하루치 거래를 모아 계좌별로 정산하는 배치 프로그램입니다.
핵심은 기능 개수가 아니라 **"두 번 실행해도, 중간에 실패해도, 돈이 두 번 나가거나 사라지지 않는다"**는 보장입니다.

스타트업에서 정산 데이터의 중복 반영을 방지했던 경험을 은행 도메인으로 확장한 포트폴리오 프로젝트입니다.

## 무엇을 보장하나

| 보장 | 방법 |
|---|---|
| 같은 거래가 두 번 적재되지 않음 | `transactionKey` 유니크 제약 + 수집 시 기존 거래 반환 |
| 같은 정산 배치가 두 개 생기지 않음 | `settlementKey` 유니크 제약 |
| 정산을 두 번 실행해도 잔액은 한 번만 반영 | 완료 배치는 재실행 시 기존 결과 반환, 정산된 거래는 다시 처리하지 않음 |
| 같은 계좌가 한 배치에서 두 번 반영되지 않음 | `(batch_id, account_id)` 유니크 제약 |
| 한 계좌 실패가 전체를 막지 않음 | 계좌 단위 트랜잭션. 실패 계좌 거래는 `PENDING`으로 남아 재처리 대상 |
| 동시 실행 방지 | 배치 행 잠금(`select ... for update`)으로 상태 전이를 한 요청만 수행, 실행 중 재실행은 409 |
| 정산 결과가 맞는지 검증 가능 | 대사(reconciliation): entry 순액 합계 vs 원거래 합계, 계좌별 순액, 잔액 변화량을 독립 재계산 |
| 누가 무엇을 했는지 추적 가능 | 계좌 개설·거래 수집·정산 생성/시작/완료 감사 로그 |

## 설계 결정과 이유

- **돈은 `long` 원 단위 정수.** 부동소수점 오차가 돈에 닿지 않게 하고, 합산은 `Math.addExact`로 오버플로를 예외로 드러냅니다.
- **상태 머신.** 배치: `READY → RUNNING → COMPLETED | PARTIALLY_FAILED → RUNNING(재처리)`. 거래: `PENDING → SETTLED` 한 방향만 허용하고, 이미 정산된 거래를 다시 정산하려 하면 예외를 던집니다.
- **트랜잭션 경계는 계좌 단위.** 전체를 한 트랜잭션으로 묶으면 한 계좌의 잔액 부족이 수만 계좌 정산을 롤백합니다. 반대로 계좌 단위로 나누면 부분 실패를 격리하고 실패분만 재처리할 수 있습니다.
- **상태 전이는 짧은 트랜잭션으로 분리(`BatchClaimer`).** 행 잠금을 정산 내내 잡지 않고, `RUNNING` 전이 순간만 잠급니다. 두 번째 실행 요청은 잠금 해제 후 `RUNNING`을 보고 409로 거부됩니다.
- **실패를 숨기지 않음.** 잔액 부족 계좌는 entry에 실패 사유와 함께 기록되고 배치는 `PARTIALLY_FAILED`가 됩니다. 성공한 것처럼 보이게 만들지 않습니다.
- **대사는 정산 코드와 독립적으로 재계산.** 정산 로직의 버그를 같은 로직으로 검증하면 못 잡으므로, 원거래 테이블에서 다시 합산해 entry와 비교합니다.

## 구조

```
src/main/java/com/banksettlement/
├── domain/          # 엔티티와 규칙 (Account, Transaction, SettlementBatch, SettlementEntry, AuditLog)
├── application/     # 유스케이스 (수집, 정산 실행, 계좌 단위 처리, 대사)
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

# 정산 배치 생성 → 실행 (두 번 실행해도 결과 동일)
curl -X POST localhost:8080/api/settlements -H 'Content-Type: application/json' \
  -d '{"settlementKey":"2026-12-17-DAILY","businessDate":"2026-12-17","actor":"operator"}'
curl -X POST localhost:8080/api/settlements/1/execute -H 'Content-Type: application/json' \
  -d '{"actor":"operator"}'

# 대사 검증
curl localhost:8080/api/settlements/1/reconciliation

# 감사 로그
curl localhost:8080/api/audit-logs
```

거래 유형: `DEPOSIT`(입금), `WITHDRAWAL`(출금), `TRANSFER_IN`(이체 입금), `TRANSFER_OUT`(이체 출금).

## 테스트

- 실행 멱등성: 정산 2회 실행 시 잔액 1회만 반영
- 수집/생성 멱등성: 같은 키 중복 요청 시 1건만 존재
- 부분 실패 후 재처리: 잔액 부족 계좌만 실패하고, 입금 후 재실행하면 실패분만 반영되며 성공 계좌는 중복 반영되지 않음
- 대사 불일치 탐지: entry를 DB에서 직접 오염시키면 불일치 계좌를 특정
- 동시 실행 방지: `RUNNING` 배치 재실행 거부
- 금액 검증, 감사 로그, API 전체 흐름과 오류 응답(400/404)

## 면접 talking points

1. **멱등성을 어디서 보장했나** — 애플리케이션 체크만으로는 동시 요청 경합을 못 막으므로, 최종 방어선은 DB 유니크 제약(`transactionKey`, `settlementKey`, `(batch, account)`)에 두고 애플리케이션은 기존 결과를 돌려주는 방식으로 설계했습니다.
2. **왜 계좌 단위 트랜잭션인가** — 전체 롤백 vs 부분 실패 격리의 트레이드오프. 은행 정산은 "전부 아니면 전무"보다 "성공분 확정 + 실패분 재처리"가 운영에 맞다고 판단했습니다.
3. **동시 실행을 어떻게 막았나** — 분산 락 없이 DB 행 잠금으로 상태 전이만 직렬화했습니다. 단일 DB에서는 이걸로 충분하고, 다중 인스턴스에서도 DB가 공유되므로 동작합니다.
4. **대사를 왜 따로 뒀나** — 정산이 "성공했다"는 상태값과 실제 금액이 맞는지는 별개 문제입니다. 원거래에서 독립 재계산해야 로직 버그와 데이터 오염을 잡을 수 있습니다.
5. **아직 안 한 것(정직하게)** — 대용량 배치의 청크 처리/병렬화, 정산 취소·역분개, 영업일 캘린더, 인증/권한, 실제 코어뱅킹 연동은 범위 밖입니다. 다음 단계라면 청크 단위 커밋과 역분개부터 붙이겠습니다.
