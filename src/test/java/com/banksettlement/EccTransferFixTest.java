package com.banksettlement;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.banksettlement.application.*;
import com.banksettlement.config.TransferProperties;
import com.banksettlement.domain.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.*;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * ECC 감사 B 담당(이체·수집·아웃박스·입력검증) 수정 검증.
 * 중요1 아웃박스 lease 회수, 중요4 수집 멱등성 내용 충돌, 중요5 동시 중복 409,
 * 중요6 transferId 없는 이체 거부·쌍 영업일 불일치, 중요7 payload JSON·로그 마스킹,
 * 중요9 입력 길이·금액 상한.
 * 관리자 토큰은 테스트 전용 값이며 실제 배포 토큰과 무관하다.
 */
@SpringBootTest(properties = "app.security.admin-token=test-admin-token")
@AutoConfigureMockMvc
class EccTransferFixTest extends SettlementTestSupport {
    private static final String TOKEN = "test-admin-token";

    @Autowired MockMvc mockMvc;
    @Autowired OutboxClaimer claimer;
    @Autowired Clock clock;
    @Autowired ObjectMapper objectMapper;
    @Autowired TransactionTemplate txTemplate;
    @PersistenceContext EntityManager entityManager;

    private ResultActions postJson(String path, String body) throws Exception {
        return mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                .header("X-Admin-Token", TOKEN).content(body));
    }

    private OutboxRelayService relayWith(NotificationSender sender, int maxAttempts) {
        TransferProperties properties = new TransferProperties(null, null,
                new TransferProperties.Outbox(maxAttempts, false, null));
        return new OutboxRelayService(claimer, outboxRepo, sender, properties, clock);
    }

    private OutboxEvent onlyEvent() {
        List<OutboxEvent> events = outboxRepo.findAll();
        assertThat(events).hasSize(1);
        return events.get(0);
    }

    private void makeTransfer() {
        Account from = open(200_000);
        Account to = open(0);
        transferService.transfer("key-ecc-outbox" + suffix, from.getId(), to.getId(),
                30_000, "tester", null);
    }

    /** 선점 시각을 lease(5분)보다 오래된 것으로 되돌려 워커 사망 상황을 재현한다. */
    private void backdateClaim(Long eventId) {
        txTemplate.executeWithoutResult(status -> entityManager
                .createNativeQuery("update outbox_events "
                        + "set claimed_at = current_timestamp - interval '10' minute where id = :id")
                .setParameter("id", eventId).executeUpdate());
    }

    @Test @DisplayName("아웃박스: 선점한 워커가 죽어 SENDING에 고착돼도 lease 만료 뒤 회수돼 재발송된다")
    void stuckSendingIsReclaimedAfterLeaseExpiry() {
        makeTransfer();
        OutboxEvent event = onlyEvent();

        // 워커가 선점만 하고 죽은 상황: 완료/실패 기록 없이 SENDING에 남는다.
        OutboxEvent claimed = claimer.claim(event.getId()).orElseThrow();
        assertThat(claimed.getStatus()).isEqualTo(OutboxStatus.SENDING);
        assertThat(claimed.getClaimToken()).isNotBlank();
        assertThat(claimed.getClaimedAt()).isNotNull();

        AtomicInteger sendCount = new AtomicInteger();
        OutboxRelayService relay = relayWith(e -> sendCount.incrementAndGet(), 5);

        // lease가 살아 있는 동안은 다른 워커가 집어가지 않는다.
        assertThat(relay.relayPending(10).claimed()).isZero();
        assertThat(sendCount.get()).isZero();

        // lease 만료 뒤에는 회수돼 재발송되고 SENT로 끝난다.
        backdateClaim(event.getId());
        OutboxRelayService.RelayResult result = relay.relayPending(10);
        assertThat(result.sent()).isEqualTo(1);
        assertThat(sendCount.get()).isEqualTo(1);
        OutboxEvent sent = onlyEvent();
        assertThat(sent.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(sent.getSentAt()).isNotNull();
        assertThat(sent.getClaimedAt()).isNull();
        assertThat(sent.getClaimToken()).isNull();
    }

    @Test @DisplayName("아웃박스: lease를 잃은 옛 워커의 토큰으로는 완료/실패 전이가 되지 않는다")
    void staleClaimTokenCannotTransition() {
        makeTransfer();
        Long eventId = onlyEvent().getId();

        String staleToken = claimer.claim(eventId).orElseThrow().getClaimToken();
        backdateClaim(eventId);
        String freshToken = claimer.claim(eventId).orElseThrow().getClaimToken();
        assertThat(freshToken).isNotEqualTo(staleToken);

        assertThat(claimer.markSent(eventId, staleToken, Instant.now())).isFalse();
        assertThat(claimer.recordFailure(eventId, staleToken, "늦은 실패", 5)).isFalse();
        OutboxEvent stillSending = onlyEvent();
        assertThat(stillSending.getStatus()).isEqualTo(OutboxStatus.SENDING);
        assertThat(stillSending.getAttemptCount()).isZero();

        assertThat(claimer.markSent(eventId, freshToken, Instant.now())).isTrue();
        assertThat(onlyEvent().getStatus()).isEqualTo(OutboxStatus.SENT);
    }

    @Test @DisplayName("수집: 같은 키로 다른 금액·계좌가 오면 조용히 성공 처리하지 않고 409로 거부한다")
    void collectSameKeyDifferentContentConflicts() throws Exception {
        Account account = open(0);
        Account other = open(0);
        Transaction first = transactionService.collect("ecc-dup" + suffix, account.getId(),
                TransactionType.DEPOSIT, 10_000, DAY, "tester");

        // 같은 내용 재수집은 기존 거래를 그대로 돌려준다(멱등).
        Transaction again = transactionService.collect("ecc-dup" + suffix, account.getId(),
                TransactionType.DEPOSIT, 10_000, DAY, "tester");
        assertThat(again.getId()).isEqualTo(first.getId());

        assertThatThrownBy(() -> transactionService.collect("ecc-dup" + suffix, account.getId(),
                TransactionType.DEPOSIT, 20_000, DAY, "tester"))
                .isInstanceOf(IdempotencyConflictException.class);
        assertThatThrownBy(() -> transactionService.collect("ecc-dup" + suffix, other.getId(),
                TransactionType.DEPOSIT, 10_000, DAY, "tester"))
                .isInstanceOf(IdempotencyConflictException.class);
        assertThat(transactions.countByTransactionKey("ecc-dup" + suffix)).isEqualTo(1);

        postJson("/api/transactions", """
                {"transactionKey":"ecc-dup%s","accountId":%d,"type":"DEPOSIT","amount":30000,
                 "businessDate":"2026-12-17","actor":"tester"}"""
                .formatted(suffix, account.getId()))
                .andExpect(status().isConflict());
    }

    @Test @DisplayName("동시 중복 수집·개설은 500이 아니라 충돌(409)로 떨어지고 한 건만 남는다")
    void concurrentDuplicatesConflictNotServerError() throws Exception {
        Account account = open(0);
        List<Object> collectOutcomes = runConcurrently(
                () -> transactionService.collect("ecc-race" + suffix, account.getId(),
                        TransactionType.DEPOSIT, 10_000, DAY, "tester"),
                () -> transactionService.collect("ecc-race" + suffix, account.getId(),
                        TransactionType.DEPOSIT, 10_000, DAY, "tester"));
        assertThat(transactions.countByTransactionKey("ecc-race" + suffix)).isEqualTo(1);
        assertThat(collectOutcomes).anyMatch(o -> o instanceof Transaction);
        assertThat(collectOutcomes).filteredOn(o -> o instanceof Throwable)
                .allMatch(o -> o instanceof DataIntegrityViolationException);

        String number = "700-1001" + suffix;
        List<Object> openOutcomes = runConcurrently(
                () -> accountService.open(number, "홍길동", 0, "tester"),
                () -> accountService.open(number, "홍길동", 0, "tester"));
        assertThat(openOutcomes).filteredOn(o -> o instanceof Account).hasSize(1);
        assertThat(openOutcomes).filteredOn(o -> o instanceof Throwable)
                .allMatch(o -> o instanceof DataIntegrityViolationException);
        assertThat(accountRepo.findAll().stream()
                .filter(a -> a.getAccountNumber().equals(number))).hasSize(1);

        // API 응답으로는 일반화된 409다(계좌번호 존재를 구분해 알려주지 않는다).
        String body = postJson("/api/accounts", """
                {"accountNumber":"%s","ownerName":"홍길동","openingBalance":0,"actor":"tester"}"""
                .formatted(number))
                .andExpect(status().isConflict())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain(number);
    }

    @Test @DisplayName("수집: transferId 없는 이체 거래는 400으로 거부되고, 쌍 영업일이 다르면 거부된다")
    void transferLegWithoutTransferIdRejected() throws Exception {
        Account sender = open(100_000);
        Account receiver = open(0);

        assertThatThrownBy(() -> transactionService.collect("ecc-noid" + suffix, sender.getId(),
                TransactionType.TRANSFER_OUT, 30_000, DAY, "tester"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("transferId");
        postJson("/api/transactions", """
                {"transactionKey":"ecc-noid-api%s","accountId":%d,"type":"TRANSFER_IN","amount":30000,
                 "businessDate":"2026-12-17","actor":"tester"}"""
                .formatted(suffix, receiver.getId()))
                .andExpect(status().isBadRequest());
        assertThat(transactions.count()).isZero();

        // 쌍의 영업일이 다르면 영원히 PENDING이 되므로 수집 시점에 거부한다.
        transactionService.collect("ecc-pair-out" + suffix, sender.getId(),
                TransactionType.TRANSFER_OUT, 30_000, DAY, "ecc-pair" + suffix, "tester");
        assertThatThrownBy(() -> transactionService.collect("ecc-pair-in" + suffix, receiver.getId(),
                TransactionType.TRANSFER_IN, 30_000, DAY.plusDays(1), "ecc-pair" + suffix, "tester"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("영업일");

        // 요청일이 주말로 달라도 이월 후 영업일이 같으면 같은 쌍으로 허용된다.
        transactionService.collect("ecc-wk-out" + suffix, sender.getId(),
                TransactionType.TRANSFER_OUT, 10_000, LocalDate.of(2026, 12, 19),
                "ecc-wk" + suffix, "tester");
        Transaction rolledIn = transactionService.collect("ecc-wk-in" + suffix, receiver.getId(),
                TransactionType.TRANSFER_IN, 10_000, LocalDate.of(2026, 12, 20),
                "ecc-wk" + suffix, "tester");
        assertThat(rolledIn.getBusinessDate()).isEqualTo(LocalDate.of(2026, 12, 21));
    }

    @Test @DisplayName("아웃박스 payload는 Jackson JSON이라 따옴표 포함 계좌번호로도 깨지지 않고, 로그에는 계좌·금액이 남지 않는다")
    void payloadIsValidJsonAndLogMasksSensitiveData() throws Exception {
        String quotedNumber = "110\"evil" + suffix;
        Account from = accountService.open(quotedNumber, "홍길동", 100_000, "tester");
        Account to = open(0);
        transferService.transfer("key-ecc-payload" + suffix, from.getId(), to.getId(),
                30_000, "tester", null);

        OutboxEvent event = onlyEvent();
        JsonNode payload = objectMapper.readTree(event.getPayload());
        assertThat(payload.get("fromAccountNumber").asText()).isEqualTo(quotedNumber);
        assertThat(payload.get("amount").asLong()).isEqualTo(30_000);
        assertThat(payload.get("eventId").asText()).startsWith("transfer-completed-");

        Logger logger = (Logger) LoggerFactory.getLogger(LoggingNotificationSender.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            new LoggingNotificationSender().send(event);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
        assertThat(appender.list).hasSize(1);
        String logged = appender.list.get(0).getFormattedMessage();
        assertThat(logged).contains("payload=***")
                .doesNotContain(quotedNumber)
                .doesNotContain("30000")
                .doesNotContain(event.getPayload());
    }

    @Test @DisplayName("입력 검증: 계좌번호 형식·길이·금액 상한 위반은 400으로 떨어진다")
    void inputValidationRejectsWithBadRequest() throws Exception {
        // 계좌번호에 따옴표/문자 포함
        postJson("/api/accounts",
                "{\"accountNumber\":\"110\\\"evil\",\"ownerName\":\"홍길동\","
                        + "\"openingBalance\":0,\"actor\":\"tester\"}")
                .andExpect(status().isBadRequest());
        // 개설 잔액 상한 초과(돈 창조 방지)
        postJson("/api/accounts", """
                {"accountNumber":"700-2001%s","ownerName":"홍길동","openingBalance":%d,"actor":"tester"}"""
                .formatted(suffix, AccountService.MAX_OPENING_BALANCE + 1))
                .andExpect(status().isBadRequest());
        // 예금주 이름 길이 초과
        postJson("/api/accounts", """
                {"accountNumber":"700-2002%s","ownerName":"%s","openingBalance":0,"actor":"tester"}"""
                .formatted(suffix, "가".repeat(51)))
                .andExpect(status().isBadRequest());

        Account account = open(0);
        // 거래 키 길이 초과
        postJson("/api/transactions", """
                {"transactionKey":"%s","accountId":%d,"type":"DEPOSIT","amount":1000,
                 "businessDate":"2026-12-17","actor":"tester"}"""
                .formatted("k".repeat(81), account.getId()))
                .andExpect(status().isBadRequest());
        // 수집 금액 상한 초과
        postJson("/api/transactions", """
                {"transactionKey":"ecc-big%s","accountId":%d,"type":"DEPOSIT","amount":%d,
                 "businessDate":"2026-12-17","actor":"tester"}"""
                .formatted(suffix, account.getId(), TransactionService.MAX_AMOUNT + 1))
                .andExpect(status().isBadRequest());
        // 이체 금액 상한 초과
        Account other = open(0);
        mockMvc.perform(post("/api/transfers").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Admin-Token", TOKEN)
                        .header("Idempotency-Key", "ecc-big-transfer" + suffix)
                        .content("""
                                {"fromAccountId":%d,"toAccountId":%d,"amount":%d,"actor":"tester"}"""
                                .formatted(account.getId(), other.getId(),
                                        TransferService.MAX_AMOUNT + 1)))
                .andExpect(status().isBadRequest());
        // 정산 키 길이 초과 / 역분개 사유 길이 초과
        postJson("/api/settlements", """
                {"settlementKey":"%s","businessDate":"2026-12-17","actor":"tester"}"""
                .formatted("s".repeat(81)))
                .andExpect(status().isBadRequest());
        postJson("/api/settlements/1/reverse", """
                {"actor":"tester","reason":"%s"}""".formatted("사".repeat(501)))
                .andExpect(status().isBadRequest());

        // 서비스 계층에서도 상한을 강제한다(DTO를 거치지 않는 호출 경로 방어).
        assertThatThrownBy(() -> accountService.open("700-2003" + suffix, "홍길동",
                AccountService.MAX_OPENING_BALANCE + 1, "tester"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> transactionService.collect("ecc-big-svc" + suffix, account.getId(),
                TransactionType.DEPOSIT, TransactionService.MAX_AMOUNT + 1, DAY, "tester"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> transferService.transfer("ecc-big-svc" + suffix,
                account.getId(), other.getId(), TransferService.MAX_AMOUNT + 1, "tester", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test @DisplayName("에러 응답에는 계좌번호·잔액·금액이 노출되지 않는다")
    void errorResponseDoesNotExposeBalanceOrAmount() throws Exception {
        Account poor = accountService.open("700-3001" + suffix, "홍길동", 10_000, "tester");
        Account to = open(0);
        mockMvc.perform(post("/api/transfers").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Admin-Token", TOKEN)
                        .header("Idempotency-Key", "ecc-poor" + suffix)
                        .content("""
                                {"fromAccountId":%d,"toAccountId":%d,"amount":30000,"actor":"tester"}"""
                                .formatted(poor.getId(), to.getId())))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value("잔액 부족으로 처리할 수 없습니다."));

        Account rich = accountService.open("700-3002" + suffix, "홍길동", 10_000_000, "tester");
        mockMvc.perform(post("/api/transfers").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Admin-Token", TOKEN)
                        .header("Idempotency-Key", "ecc-limit" + suffix)
                        .content("""
                                {"fromAccountId":%d,"toAccountId":%d,"amount":5000001,"actor":"tester"}"""
                                .formatted(rich.getId(), to.getId())))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value("이체 한도를 초과했습니다."));
    }

    /** 두 작업을 시작 게이트에서 동시에 출발시켜 결과(또는 예외)를 모은다. */
    private List<Object> runConcurrently(Callable<?> first, Callable<?> second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ConcurrentLinkedQueue<Object> outcomes = new ConcurrentLinkedQueue<>();
        try {
            for (Callable<?> task : List.of(first, second)) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        if (!start.await(10, TimeUnit.SECONDS))
                            throw new IllegalStateException("시작 게이트 타임아웃");
                        outcomes.add(task.call());
                    } catch (Throwable t) {
                        outcomes.add(t);
                    }
                });
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }
        return List.copyOf(outcomes);
    }
}
