# 은행 정산 프로그램 (Bank Settlement)

[![CI](https://github.com/Yes-000/bank-settlement/actions/workflows/ci.yml/badge.svg)](https://github.com/Yes-000/bank-settlement/actions/workflows/ci.yml)

하루치 거래를 모아 계좌별로 정산하는 배치 프로그램에, 고객이 앱에서 누르는 **실시간 이체 API**를 얹은 포트폴리오 프로젝트입니다.
기능 개수가 아니라 **"두 번 실행해도, 중간에 실패해도, 돈이 두 번 나가거나 사라지지 않는다"**는 보장이 핵심입니다.

> **테스트 전용 프로젝트입니다.** 실제 은행 거래와 연결되지 않으며, 실제 돈을 다루지 않습니다.
> 공개 배포 시에는 관리자 토큰을 아는 본인만 데이터를 변경할 수 있게 설계했고(아래 보안 절), 토큰 없이 배포하면 변경 API가 닫힙니다.

스타트업에서 정산 데이터의 중복 반영을 방지했던 경험을 은행 도메인으로 확장했습니다.

## 핵심 보장 5가지

1. **실행 멱등성** — 정산을 두 번 실행해도 잔액은 한 번만 반영됩니다. 완료 배치 재실행은 기존 결과를 돌려주고, 키만 다른 배치 두 개가 동시에 돌아도 이체 쌍·단독 거래 모두 조건부 상태 전이(`PENDING`일 때만 반영)로 한 번만 반영됩니다. 실행 주체는 토큰(fencing)으로 구분해, 죽은 것으로 판정된 옛 실행이 뒤늦게 배치를 되살리지 못합니다.
2. **부분 실패 격리** — 한 계좌의 잔액 부족이 전체 정산을 막지 않습니다. 단독 거래는 계좌 단위(100계좌 청크 커밋), 이체는 쌍 단위로 처리하고 반영 전 시뮬레이션으로 실패 단위만 보류합니다. 실패는 사유와 함께 기록되고 배치는 `PARTIALLY_FAILED`가 됩니다.
3. **역분개** — 정산 취소는 삭제가 아니라 반대 분개입니다. 원본 entry·거래는 남고, 두 번 취소해도 한 번만 원복되며, 원복 시 음수가 되는 계좌가 있으면 부분 취소 없이 전체를 거부합니다.
4. **이체 멱등성** — 멱등성 키로 버튼을 두 번 눌러도 한 번만 빠져나갑니다. 재전송은 기존 결과(201→200), 같은 키를 다른 내용으로 쓰면 성공으로 위장하지 않고 409. 잔액·1회/1일 한도는 계좌 잠금 아래에서 검증해 동시 이체가 함께 한도를 넘지 못합니다.
5. **아웃박스** — 알림 이벤트를 이체와 같은 트랜잭션에 기록해, 돈이 움직였으면 이벤트도 반드시 존재합니다. 워커는 lease(선점 만료) 방식으로 가져가며, 워커가 죽어 고착된 이벤트도 만료 후 회수돼 재발송됩니다. 전달 보장은 at-least-once이고 payload의 `eventId`로 수신 쪽이 중복을 걸러냅니다.

그 밖의 보장: 수집 멱등성(같은 키·다른 내용이면 409), 하트비트 기반 RUNNING 복구, 주말·공휴일 거래의 다음 영업일 이월, 대사(reconciliation)로 entry·원거래·역분개·실시간 쌍을 독립 재계산(늦게 들어온 미정산 거래도 숨기지 않고 노출), 감사 로그(행위자는 서버가 인증 주체로 기록), 이상거래 플래그(차단 없이 기록).

## 설계 결정과 이유

- **돈은 `long` 원 단위 정수**, 합산은 `Math.addExact`로 오버플로를 예외로 드러냅니다. 개설 잔액·거래 금액에는 상한이 있어 입력으로 돈을 만들 수 없습니다.
- **최종 방어선은 DB 제약.** 애플리케이션 체크는 동시 요청 경합을 못 막으므로 유니크 제약(`transactionKey`, `settlementKey`, `(batch, account)`, 역분개의 `original_entry_id`)과 조건부 UPDATE가 최종 판정입니다. 제약 위반은 500이 아니라 409로 응답합니다.
- **상태 전이는 짧은 트랜잭션으로 분리(`BatchClaimer`).** 행 잠금은 `RUNNING` 전이 순간만 잡고, claim마다 실행 토큰을 발급해 heartbeat/finish가 소유권을 검사합니다.
- **계좌 잠금은 항상 id 오름차순**이라 이체·청크·역분개 어디서도 교착이 없습니다.
- **이체 쌍은 함께 반영되거나 함께 보류.** 상대 거래 미수집·금액 불일치·`transferId` 없는 이체는 한쪽만 정산하지 않습니다(수집 단계에서도 거부). 처리 순서는 단독 거래 먼저, 이체 나중 — 같은 날 입금이 먼저 반영돼야 그 돈으로 나가는 이체가 보류되지 않기 때문입니다.
- **완료 후 늦게 들어온 거래**는 대사에서 미정산 건수로 드러나고, 배치를 재실행하면 추가 정산됩니다. 거짓 `balanced=true`를 내지 않습니다.
- **실시간 이체와 배치의 공존.** 실시간 거래는 `SETTLED`·`REALTIME` 채널로 기록돼 배치가 건너뛰고, 원장은 하나로 유지해 거래내역과 대사에서 흐름이 끊기지 않습니다.
- **PENDING 조회는 커서 스트리밍**, IN 목록은 1,000건 단위로 나눠 PostgreSQL 바인드 파라미터 한계를 넘지 않습니다.
- **영업일 이월은 수집과 배치 생성 양쪽에 같은 규칙**, 원래 요청일은 `requestedDate`로 보존합니다. 공휴일 목록은 설정 파일 데이터(2026~2027 수록)이며, 목록 범위를 벗어난 연도는 경고 로그를 남깁니다.

## 보안

- **변경 API는 관리자 토큰 필수.** 환경변수 `ADMIN_TOKEN`(기본값 없음)을 `X-Admin-Token` 헤더로 보내야 합니다. 토큰이 설정되지 않으면 `/api/**` 전체가 503으로 닫힙니다(fail-closed). 조회 API도 기본은 토큰이 필요합니다.
- **데모 프로필(`--spring.profiles.active=demo`)**에서는 조회만 무토큰으로 열리고 변경은 토큰이 있어도 403입니다. 데모 시드만 예외로, demo 프로필 + 토큰 + `confirm=true`가 모두 있어야 실행됩니다.
- `actor`는 클라이언트 입력이 아니라 서버가 인증 주체(`admin`/`demo-readonly`)로 기록합니다.
- 레이트 리밋(변경 API, IP별), 보안 헤더(CSP 등), 본문 크기 제한, 에러 응답에서 잔액·계좌번호 비노출, 입력 길이·금액 상한 검증.
- DB 비밀번호 기본값이 없습니다. `DB_PASSWORD` 없이 기동하면 실패합니다. docker-compose의 PostgreSQL 포트는 `127.0.0.1`에만 바인딩됩니다.

## 처리량 측정

`SettlementThroughputTest`가 계좌 10,000개 × 거래 10건 = **100,000건** 정산 시간을 잽니다(수집 제외, 실행만).

| 측정 | 결과 |
|---|---|
| 환경 | H2 인메모리, Temurin JDK 21, CPU 쿼터 약 1.5코어, 청크 병렬 4스레드 |
| ECC 감사 수정 후 재측정 (1회, 2026-12-18) | 40.5초, 약 **2,470건/초** |
| 수정 전 (3회) | 15.9초 / 15.1초 / 15.7초, 약 6,300~6,600건/초 |
| 수정 전 PostgreSQL 17.5 로컬 (2회) | 14.8초 / 13.7초, 약 6,700~7,300건/초 |

수정 후 느려진 것은 사실입니다. 동시 실행 이중 반영을 막는 잠금 후 상태 재조회와 조건부 전이 검사가 청크마다 추가됐고, 그 비용이 이 환경(H2 + 좁은 CPU 쿼터)에서 크게 나타났습니다. 정확성 보장을 처리량보다 앞에 둔 선택이며, 병목 구간 프로파일링과 재최적화는 남은 과제입니다. 측정하지 않은 것은 주장하지 않습니다.

```bash
./mvnw test -Dtest=SettlementThroughputTest
```

## 구조

```
src/main/java/com/banksettlement/
├── domain/          # 엔티티와 규칙
├── application/     # 유스케이스 (수집, 정산, 역분개, 대사, 복구, 실시간 이체, 아웃박스)
├── infrastructure/  # Spring Data JPA 리포지토리
├── config/          # 설정 프로퍼티, Clock, 인증 필터
└── api/             # REST 컨트롤러, DTO, 예외 처리
src/main/resources/db/migration/   # Flyway V1~V4 (스키마 소유권은 여기)
.github/workflows/ci.yml           # CI: 정확성 테스트는 PostgreSQL 서비스로, 처리량은 수동/주간 분리
```

스키마는 JPA가 만들지 않습니다. Flyway 마이그레이션(V1 정산, V2 실시간 이체/아웃박스, V3 거래 표시, V4 실행 토큰·아웃박스 lease·CHECK 제약·인덱스)이 적용되고 JPA는 `validate`만 합니다. 테스트(H2)도 같은 마이그레이션을 적용합니다.

## 실행 방법

전제: **JDK 21** 필수, Docker(실제 실행 시).

### 테스트 (DB 불필요, H2 사용)

```bash
./mvnw test
```

### 실제 실행 (PostgreSQL 17)

```bash
export DB_PASSWORD='원하는-비밀번호'        # 필수, 기본값 없음
export ADMIN_TOKEN='원하는-관리자-토큰'     # 필수, 없으면 API가 닫힘
docker compose up -d                        # PostgreSQL 17, 127.0.0.1:5432
./mvnw spring-boot:run                      # http://localhost:8080
```

DB가 준비될 때까지 몇 초 걸릴 수 있습니다(`docker compose ps`의 healthcheck 확인). 기존 PostgreSQL 16 볼륨이 있으면 17 이미지로 기동되지 않으니 `docker compose down -v` 후 다시 올리세요.

화면만 구경하려면 데모 프로필로 실행하세요. 조회는 열리고 변경은 막힙니다.

```bash
ADMIN_TOKEN='원하는-관리자-토큰' DB_PASSWORD='원하는-비밀번호' \
  ./mvnw spring-boot:run -Dspring-boot.run.profiles=demo
```

브라우저에서 `http://localhost:8080`을 열면 모바일 앱 폭 화면이 뜹니다(별도 빌드 없음, 모든 숫자는 실제 API 응답). 화면 상단에서 관리자 토큰을 입력하면 변경 동작이 열립니다. 처음에는 계좌가 없어 빈 화면이고, "데모 계좌 만들기" 버튼이 실제 수집·정산을 실행해 내역을 만듭니다(고정 키라 여러 번 눌러도 멱등). 완료 화면의 "같은 요청 다시 보내기"로 멱등성을 화면에서 증명할 수 있습니다.

<!-- 스크린샷 자리: docs/screenshot-home.png 등을 추가하면 여기에 삽입 -->

### API 예시

모든 호출에 관리자 토큰 헤더가 필요합니다.

```bash
export TOKEN='원하는-관리자-토큰'
# 계좌 개설 (응답의 id를 이후 예시에서 사용. 재실행하면 id가 달라지니 응답 값을 쓰세요)
curl -X POST localhost:8080/api/accounts -H 'Content-Type: application/json' -H "X-Admin-Token: $TOKEN" \
  -d '{"accountNumber":"110-222-333","ownerName":"김토스","openingBalance":200000}'

# 거래 수집 (같은 transactionKey 재전송은 한 건만 적재, 다른 내용이면 409)
curl -X POST localhost:8080/api/transactions -H 'Content-Type: application/json' -H "X-Admin-Token: $TOKEN" \
  -d '{"transactionKey":"tx-1","accountId":1,"type":"DEPOSIT","amount":30000,"businessDate":"2026-12-17"}'

# 정산 배치 생성 → 실행 (두 번 실행해도 결과 동일)
curl -X POST localhost:8080/api/settlements -H 'Content-Type: application/json' -H "X-Admin-Token: $TOKEN" \
  -d '{"settlementKey":"2026-12-17-DAILY","businessDate":"2026-12-17"}'
curl -X POST localhost:8080/api/settlements/1/execute -H 'Content-Type: application/json' -H "X-Admin-Token: $TOKEN" -d '{}'

# 역분개 (사유 필수, 두 번 호출해도 한 번만 원복)
curl -X POST localhost:8080/api/settlements/1/reverse -H 'Content-Type: application/json' -H "X-Admin-Token: $TOKEN" \
  -d '{"reason":"영업일 착오"}'

# 대사 / 실패 목록 / 감사 로그 (목록은 page·size 페이지네이션)
curl -H "X-Admin-Token: $TOKEN" localhost:8080/api/settlements/1/reconciliation
curl -H "X-Admin-Token: $TOKEN" 'localhost:8080/api/audit-logs?page=0&size=50'

# 실시간 이체 (멱등성 키 헤더 필수, 재전송은 200으로 기존 결과)
curl -X POST localhost:8080/api/transfers -H 'Content-Type: application/json' -H "X-Admin-Token: $TOKEN" \
  -H 'Idempotency-Key: 9f1c2a7e-...' \
  -d '{"fromAccountId":1,"toAccountId":2,"amount":30000,"memo":"점심값"}'
```

거래 유형: `DEPOSIT`, `WITHDRAWAL`, `TRANSFER_IN`, `TRANSFER_OUT`(이체는 `transferId` 필수).

## 테스트 (86개, 처리량 포함)

핵심 보장마다 대응 테스트가 있고, 이름이 보장 문장입니다. 주요 범위:

- 실행/수집/생성 멱등성, 키만 다른 동시 배치에서도 잔액 1회 반영, stale 실행 fencing
- 부분 실패 격리·재처리, 이체 원자성, 역분개(중복 취소·원복 불가 거부), 대사 불일치 탐지·늦은 거래 노출
- 동시성: 같은 배치 8스레드 실행, 동시 역분개, 같은 키 동시 이체, 동시 출금, 1일 한도 동시 경합, 반대 방향 이체 교착 없음
- RUNNING 복구(하트비트 경계 포함), 영업일 이월, 병렬/스트리밍, IN 목록 상한(계좌 1,005건)
- 실시간 이체·한도 경계(자정 리셋 포함)·거래내역 커서·이상거래 플래그·아웃박스(고착 회수 포함)
- 보안: 토큰 없는 변경 거부, 데모 프로필 읽기 전용, actor 위조 무시, 레이트 리밋, 입력 검증, 에러 응답 비노출
- 처리량: 100,000건 정산 시간 측정과 합계 검증 (CI에서는 수동/주간 분리, 정확성 테스트는 PostgreSQL 서비스로 실행)

## 면접 talking points

1. **멱등성을 어디서 보장했나** — 애플리케이션 체크는 경합을 못 막으므로 DB 유니크 제약과 조건부 상태 전이가 최종 방어선입니다. 키만 다른 배치 동시 실행 테스트로 이체 쌍까지 한 번만 반영됨을 검증했습니다.
2. **왜 처리 단위를 나눴나** — 전체 롤백보다 "성공분 확정 + 실패분 재처리"가 운영에 맞다고 판단했습니다. 이체 쌍만큼은 원자성이 우선이라 한 단위로 묶었습니다.
3. **동시 실행과 죽은 실행을 어떻게 구분하나** — 행 잠금으로 상태 전이를 직렬화하고, claim마다 실행 토큰을 발급해 heartbeat/finish 소유권을 검사합니다. 하트비트가 끊긴 실행만 복구가 이어받습니다.
4. **정산 취소 시 기록을 지우나** — 지우지 않고 반대 분개를 남깁니다. 원본+역분개=0을 대사에서 검증합니다.
5. **대사를 왜 따로 뒀나** — "성공했다"는 상태값과 금액 정합성은 별개입니다. 원거래에서 독립 재계산하고, 늦게 들어온 미정산 거래도 숨기지 않습니다.
6. **이체 버튼을 두 번 누르면** — 멱등성 키 판정 세 겹(빠른 경로, 잠금 뒤 재확인, DB 유니크). 같은 키 다른 내용은 409로 거부합니다.
7. **알림이 안 가면 돈은** — 아웃박스라 돈이 움직였으면 이벤트도 존재합니다. 워커 고착은 lease 만료 회수로 풀고, 보장은 at-least-once라고 정직하게 말합니다.
8. **처리량은** — 청크 커밋·일괄 UPDATE로 3,000→6,300건/초까지 올렸지만, 동시성 방어를 강화한 뒤 재측정에서 2,470건/초로 떨어졌습니다. 정확성을 앞에 둔 선택이고, 프로파일링 후 재최적화가 남은 과제입니다.
9. **아직 안 한 것(정직하게)** — 실제 코어뱅킹 연동, 이자·수수료 상품 규칙, 실제 푸시/SMS 채널, 공휴일 자동 갱신, CI 액션 SHA 고정(오프라인이라 검증 불가, Dependabot으로 전환 예정), 커버리지 측정(JaCoCo). 인증은 관리자 토큰 방식까지 구현했고, 사용자별 계정·권한 체계는 범위 밖입니다.

## 무료 배포 (Render + Neon)

테스트 전용 데모를 무료로 공개하는 구성입니다. 실제 은행 거래와 연결되지 않으며,
`demo` 프로필로 배포해 **조회는 누구나, 데이터 변경은 관리자 토큰을 아는 본인만**
가능합니다(변경 API는 토큰이 있어도 403, 데모 시드만 토큰+`confirm=true` 필요).

- 앱: Render 무료 웹 서비스(Docker, 512MB RAM). `Dockerfile`이 JVM 힙을 256MB로 제한합니다.
- DB: Neon 무료 Postgres(만료 기한 없음). Render 무료 Postgres는 30일 만료라 쓰지 않습니다.
- 배포 정의: 레포 루트의 `render.yaml`(Blueprint). 환경변수 값은 대시보드에서 입력합니다.

### 배포 순서

1. [Neon](https://neon.com) 가입 → 프로젝트 생성 → 연결 문자열 확인.
   JDBC 형식으로 바꿉니다: `jdbc:postgresql://<host>/<db>?sslmode=require`
   (사용자명·비밀번호는 연결 문자열에서 분리해 따로 입력)
2. [Render](https://render.com) 가입 → New → Blueprint → 이 레포 연결.
   `render.yaml`을 읽어 무료 웹 서비스를 만듭니다.
3. Render 대시보드에서 환경변수 입력:
   `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`,
   `SPRING_DATASOURCE_PASSWORD`, `ADMIN_TOKEN`(본인만 아는 긴 임의 문자열).
   `SPRING_PROFILES_ACTIVE=demo`는 `render.yaml`에 이미 들어 있습니다.
4. 배포 완료 후 공개 주소에서 화면·조회 API 확인. 데모 데이터는 본인이
   `POST /api/demo/seed`에 토큰 헤더와 `confirm=true`를 붙여 넣습니다.

> 무료 서버라 15분 무접속 시 잠들고, 첫 로딩이 1분쯤 걸릴 수 있어요.

배포 주소: https://bank-settlement.onrender.com (무료 서버라 15분 무접속 시 잠들고, 첫 로딩이 1분쯤 걸릴 수 있어요)
