package dev.gbolagade.payments;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=${TEST_DB_URL:jdbc:postgresql://localhost:5432/moniepoint_build_test}")
class BankWebhookTest {

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired WebhookInbox inbox;

    @BeforeEach
    void seed() {
        jdbc.execute("TRUNCATE webhook_events, transfer_events, ledger_entries, transfers, idempotency_keys, accounts");
        jdbc.update("INSERT INTO accounts (id, balance) VALUES ('ada', 1000000), ('bank_settlement', 0)"); // ada: NGN 10,000
    }

    @Test
    void aPayoutHoldsTheMoneyUntilTheBankAnswers() throws Exception {
        String id = payout(150000); // NGN 1,500

        assertThat(status(id)).isEqualTo("PROCESSING");
        assertThat(balance("ada")).isEqualTo(850000);
        assertThat(balance("bank_settlement")).isEqualTo(150000);
    }

    @Test
    void bankSaysSuccessfulAndThePayoutSettles() throws Exception {
        String id = payout(150000);

        assertThat(webhook("evt-1", id, "SUCCESSFUL").getStatusCode().value()).isEqualTo(202);

        waitUntil(() -> "SUCCESSFUL".equals(status(id)));
        assertThat(eventState("evt-1")).isEqualTo("PROCESSED");
        assertThat(balance("ada")).isEqualTo(850000);
    }

    @Test
    void bankSaysFailedAndTheSenderIsRefunded() throws Exception {
        String id = payout(150000);

        webhook("evt-1", id, "FAILED");

        waitUntil(() -> "FAILED".equals(status(id)));
        assertThat(balance("ada")).isEqualTo(1000000);
        assertThat(balance("bank_settlement")).isEqualTo(0);
        assertThat(count("ledger_entries")).isEqualTo(4);
    }

    @Test
    void theSameFailedEventFiftyTimesAtOnceRefundsOnce() throws Exception {
        String id = payout(150000);

        List<ResponseEntity<String>> responses = fire(50, () -> webhook("evt-1", id, "FAILED"));

        assertThat(responses.stream().filter(r -> r.getStatusCode().value() == 202).count()).isEqualTo(1);
        assertThat(responses.stream().filter(r -> r.getStatusCode().value() == 200).count()).isEqualTo(49); // "duplicate"
        waitUntil(() -> "FAILED".equals(status(id)));
        Thread.sleep(300); // give the worker time to (wrongly) do anything twice
        assertThat(balance("ada")).isEqualTo(1000000); // not 1,150,000
        assertThat(count("ledger_entries")).isEqualTo(4);
    }

    @Test
    void anOutOfOrderEventIsIgnoredNotApplied() throws Exception {
        String id = payout(150000);
        webhook("evt-1", id, "SUCCESSFUL");
        waitUntil(() -> "SUCCESSFUL".equals(status(id)));

        webhook("evt-2", id, "FAILED"); // contradicts what the bank already told us

        waitUntil(() -> "IGNORED".equals(eventState("evt-2")));
        assertThat(status(id)).isEqualTo("SUCCESSFUL");
        assertThat(balance("ada")).isEqualTo(850000); // no refund for money that left
        assertThat(lastError("evt-2")).contains("cannot move from SUCCESSFUL to FAILED");
    }

    @Test
    void aForgedWebhookIsRejected() {
        String body = "{\"eventId\":\"evt-x\",\"transferId\":\"" + UUID.randomUUID() + "\",\"status\":\"FAILED\"}";

        ResponseEntity<String> r = post("/webhooks/bank", body, "0000deadbeef");

        assertThat(r.getStatusCode().value()).isEqualTo(403);
        assertThat(count("webhook_events")).isEqualTo(0);
    }

    @Test
    void anEventThatArrivesBeforeItsTransferIsRetriedUntilItFits() throws Exception {
        UUID id = UUID.randomUUID();
        webhook("evt-early", id.toString(), "SUCCESSFUL");
        waitUntil(() -> attempts("evt-early") >= 1); // first try failed: transfer not found yet

        // The transfer shows up a moment later.
        jdbc.update("UPDATE accounts SET balance = balance - 150000 WHERE id = 'ada'");
        jdbc.update("UPDATE accounts SET balance = balance + 150000 WHERE id = 'bank_settlement'");
        jdbc.update("INSERT INTO transfers (id, from_account, to_account, amount, currency, idempotency_key, status) "
                + "VALUES (?, 'ada', 'bank_settlement', 150000, 'NGN', 'late-1', 'PROCESSING')", id);

        waitUntil(() -> "PROCESSED".equals(eventState("evt-early")));
        assertThat(status(id.toString())).isEqualTo("SUCCESSFUL");
    }

    @Test
    void anEventThatKeepsFailingGoesToTheDeadLetterQueueAndCanBeReplayed() throws Exception {
        UUID id = UUID.randomUUID();
        webhook("evt-lost", id.toString(), "FAILED");

        waitUntil(() -> "DEAD".equals(eventState("evt-lost")));
        assertThat(attempts("evt-lost")).isEqualTo(4); // test config: max-attempts = 4
        assertThat(http.getForEntity("/webhooks/dead", String.class).getBody()).contains("evt-lost");

        // Someone fixes the cause (the transfer is found), then replays the event.
        jdbc.update("UPDATE accounts SET balance = balance - 150000 WHERE id = 'ada'");
        jdbc.update("UPDATE accounts SET balance = balance + 150000 WHERE id = 'bank_settlement'");
        jdbc.update("INSERT INTO transfers (id, from_account, to_account, amount, currency, idempotency_key, status) "
                + "VALUES (?, 'ada', 'bank_settlement', 150000, 'NGN', 'lost-1', 'PROCESSING')", id);
        assertThat(post("/webhooks/evt-lost/replay", "", null).getStatusCode().value()).isEqualTo(200);

        waitUntil(() -> "PROCESSED".equals(eventState("evt-lost")));
        assertThat(status(id.toString())).isEqualTo("FAILED");
        assertThat(balance("ada")).isEqualTo(1000000);
    }

    @Test
    void retryingAPayoutWithTheSameKeyMovesMoneyOnce() throws Exception {
        List<ResponseEntity<String>> responses = fire(20, () -> payoutResponse("same-key", 150000));

        assertThat(responses).allMatch(r -> r.getStatusCode().value() == 202);
        assertThat(responses.stream().map(r -> idOf(r.getBody())).distinct().count()).isEqualTo(1);
        assertThat(balance("ada")).isEqualTo(850000);
        assertThat(count("transfers")).isEqualTo(1);
    }

    // --- helpers ---

    private String payout(long amount) throws Exception {
        return idOf(payoutResponse(UUID.randomUUID().toString(), amount).getBody());
    }

    private ResponseEntity<String> payoutResponse(String key, long amount) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("Idempotency-Key", key);
        String body = "{\"fromAccount\":\"ada\",\"bankAccount\":\"0123456789\",\"amount\":" + amount + "}";
        return http.postForEntity("/payouts", new HttpEntity<>(body, h), String.class);
    }

    private ResponseEntity<String> webhook(String eventId, String transferId, String status) {
        String body = "{\"eventId\":\"" + eventId + "\",\"transferId\":\"" + transferId + "\",\"status\":\"" + status + "\"}";
        return post("/webhooks/bank", body, inbox.sign(body));
    }

    private ResponseEntity<String> post(String path, String body, String signature) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (signature != null) h.set("X-Bank-Signature", signature);
        return http.postForEntity(path, new HttpEntity<>(body, h), String.class);
    }

    private String idOf(String body) {
        try {
            JsonNode n = json.readTree(body);
            return n.get("id").asText();
        } catch (Exception e) {
            throw new IllegalStateException(body, e);
        }
    }

    private List<ResponseEntity<String>> fire(int n, Callable<ResponseEntity<String>> call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                return call.call();
            }));
        }
        start.countDown();
        List<ResponseEntity<String>> out = new ArrayList<>();
        for (Future<ResponseEntity<String>> f : futures) out.add(f.get());
        pool.shutdown();
        return out;
    }

    private static void waitUntil(Supplier<Boolean> condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.get()) {
            if (System.currentTimeMillis() > deadline) throw new AssertionError("condition not met within 10s");
            Thread.sleep(25);
        }
    }

    private String status(String transferId) {
        List<String> s = jdbc.queryForList("SELECT status FROM transfers WHERE id = ?::uuid", String.class, transferId);
        return s.isEmpty() ? null : s.get(0);
    }

    private String eventState(String eventId) {
        List<String> s = jdbc.queryForList("SELECT state FROM webhook_events WHERE event_id = ?", String.class, eventId);
        return s.isEmpty() ? null : s.get(0);
    }

    private int attempts(String eventId) {
        List<Integer> s = jdbc.queryForList("SELECT attempts FROM webhook_events WHERE event_id = ?", Integer.class, eventId);
        return s.isEmpty() ? 0 : s.get(0);
    }

    private String lastError(String eventId) {
        return jdbc.queryForObject("SELECT last_error FROM webhook_events WHERE event_id = ?", String.class, eventId);
    }

    private long balance(String account) {
        return jdbc.queryForObject("SELECT balance FROM accounts WHERE id = ?", Long.class, account);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }
}
