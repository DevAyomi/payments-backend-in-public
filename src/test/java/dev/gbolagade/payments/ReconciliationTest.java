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

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
class ReconciliationTest {

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired WebhookInbox inbox;

    @BeforeEach
    void seed() {
        jdbc.execute("TRUNCATE reconciliation_breaks, settlement_lines, settlement_reports, webhook_events, "
                + "transfer_events, ledger_entries, transfers, idempotency_keys, accounts");
        jdbc.update("INSERT INTO accounts (id, balance) VALUES ('ada', 1000000), ('bank_settlement', 0)"); // ada: NGN 10,000
    }

    @Test
    void aReportThatAgreesWithUsHasNoBreaks() throws Exception {
        String paid = settled(payout(150000), "SUCCESSFUL");
        String failed = settled(payout(250000), "FAILED");

        ResponseEntity<String> r = upload(report(line(paid, "1500.00", "SUCCESSFUL"), line(failed, "2500.00", "FAILED")));

        assertThat(r.getStatusCode().value()).isEqualTo(201);
        JsonNode body = read(r);
        assertThat(body.get("matched").asInt()).isEqualTo(2);
        assertThat(body.get("autoFixed").asInt()).isEqualTo(0);
        assertThat(body.get("needsReview").asInt()).isEqualTo(0);
        assertThat(body.get("bankTotal").asLong()).isEqualTo(150000);
        assertThat(body.get("ourTotal").asLong()).isEqualTo(150000);
        assertThat(body.get("difference").asLong()).isEqualTo(0);
    }

    @Test
    void aPayoutStuckAtProcessingIsFinishedByTheReport() throws Exception {
        String id = payout(150000); // the bank's webhook never arrives

        JsonNode body = read(upload(report(line(id, "1500.00", "SUCCESSFUL"))));

        assertThat(status(id)).isEqualTo("SUCCESSFUL");
        assertThat(balance("ada")).isEqualTo(850000); // the money left, as the bank says
        assertThat(body.get("autoFixed").asInt()).isEqualTo(1);
        assertThat(body.get("breaks").get(0).get("type").asText()).isEqualTo("STUCK_PROCESSING");
        assertThat(body.get("breaks").get(0).get("action").asText()).isEqualTo("AUTO_FIXED");
        assertThat(body.get("difference").asLong()).isEqualTo(0);
        // Support can see why the status changed.
        assertThat(http.getForObject("/transfers/" + id, String.class)).contains("reconciliation: report");
    }

    @Test
    void aStuckPayoutTheBankFailedIsRefundedOnceEvenIfTheReportIsSentAgain() throws Exception {
        String id = payout(150000);
        String file = report(line(id, "1500.00", "FAILED"));

        ResponseEntity<String> first = upload(file);
        ResponseEntity<String> again = upload(file);

        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertThat(again.getStatusCode().value()).isEqualTo(200);
        assertThat(read(again).get("id")).isEqualTo(read(first).get("id"));
        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(balance("ada")).isEqualTo(1000000); // refunded once, not twice
        assertThat(balance("bank_settlement")).isEqualTo(0);
        assertThat(count("ledger_entries")).isEqualTo(4);
        assertThat(count("settlement_reports")).isEqualTo(1);
    }

    @Test
    void everyOtherKindOfBreakGoesToAPersonAndNoMoneyMoves() throws Exception {
        String paid = settled(payout(10000), "SUCCESSFUL");       // the bank says FAILED
        String refunded = settled(payout(20000), "FAILED");       // the bank says SUCCESSFUL
        String offByAKobo = settled(payout(30000), "SUCCESSFUL"); // the bank says 300.01
        String missing = settled(payout(40000), "SUCCESSFUL");    // not in the report at all
        String twice = settled(payout(50000), "SUCCESSFUL");      // listed twice
        String unknown = UUID.randomUUID().toString();             // we never sent it
        long ada = balance("ada");
        long settlement = balance("bank_settlement");

        JsonNode body = read(upload(report(
                line(paid, "100.00", "FAILED"),
                line(refunded, "200.00", "SUCCESSFUL"),
                line(offByAKobo, "300.01", "SUCCESSFUL"),
                line(twice, "500.00", "SUCCESSFUL"),
                line(twice, "500.00", "SUCCESSFUL"),
                line(unknown, "70.00", "SUCCESSFUL"))));

        assertThat(breakTypes(body)).isEqualTo(Map.of(
                paid, "STATUS_MISMATCH",
                refunded, "STATUS_MISMATCH",
                offByAKobo, "AMOUNT_MISMATCH",
                missing, "MISSING_AT_BANK",
                twice, "DUPLICATE_LINE",
                unknown, "UNKNOWN_TO_US"));
        assertThat(body.get("needsReview").asInt()).isEqualTo(6);
        assertThat(body.get("autoFixed").asInt()).isEqualTo(0);
        assertThat(body.get("matched").asInt()).isEqualTo(0);
        assertThat(note(body, paid)).contains("ada is owed ₦100.00");
        assertThat(note(body, refunded)).contains("We are ₦200.00 short");
        assertThat(note(body, offByAKobo)).contains("We sent ₦300.00, but the bank says ₦300.01");
        // Every kobo of difference is explained by one of the breaks above.
        assertThat(body.get("bankTotal").asLong()).isEqualTo(20000 + 30001 + 50000 + 50000 + 7000);
        assertThat(body.get("ourTotal").asLong()).isEqualTo(10000 + 30000 + 40000 + 50000);
        // A person decides. Nothing moved on its own.
        assertThat(balance("ada")).isEqualTo(ada);
        assertThat(balance("bank_settlement")).isEqualTo(settlement);
        assertThat(status(paid)).isEqualTo("SUCCESSFUL");
        assertThat(status(refunded)).isEqualTo("FAILED");
    }

    @Test
    void theSameReportTwentyTimesAtOnceIsReconciledOnce() throws Exception {
        String id = payout(150000);
        String file = report(line(id, "1500.00", "FAILED"));
        Callable<ResponseEntity<String>> send = () -> upload(file);

        List<ResponseEntity<String>> responses = fire(Collections.nCopies(20, send));

        assertThat(responses.stream().filter(r -> r.getStatusCode().value() == 201).count()).isEqualTo(1);
        assertThat(responses.stream().filter(r -> r.getStatusCode().value() == 200).count()).isEqualTo(19);
        assertThat(count("settlement_reports")).isEqualTo(1);
        assertThat(balance("ada")).isEqualTo(1000000); // refunded once
        assertThat(count("ledger_entries")).isEqualTo(4);
    }

    @Test
    void lateWebhooksAndTheReportArrivingTogetherStillRefundOnce() throws Exception {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            ids.add(payout(10000)); // 10 payouts of NGN 100, all waiting at PROCESSING
        }
        String file = report(ids.stream().map(id -> line(id, "100.00", "FAILED")).toArray(String[]::new));

        // The bank's late webhooks and its end-of-day report arrive at the same moment.
        List<Callable<ResponseEntity<String>>> calls = new ArrayList<>();
        for (String id : ids) {
            calls.add(() -> webhook("evt-" + id, id, "FAILED"));
        }
        calls.add(() -> upload(file));
        fire(calls);

        waitUntil(() -> finishedEvents() == 10); // each webhook was either applied or found already done
        assertThat(ids).allMatch(id -> "FAILED".equals(status(id)));
        assertThat(balance("ada")).isEqualTo(1000000); // every payout refunded exactly once
        assertThat(balance("bank_settlement")).isEqualTo(0);
        assertThat(count("ledger_entries")).isEqualTo(10 * 4);
    }

    @Test
    void oneBadLineRejectsTheWholeReport() throws Exception {
        String id = payout(150000);

        ResponseEntity<String> r = upload(report(
                line(id, "1500.00", "FAILED"),
                line(UUID.randomUUID().toString(), "99.999", "SUCCESSFUL"))); // a fraction of a kobo

        assertThat(r.getStatusCode().value()).isEqualTo(400);
        assertThat(r.getBody()).contains("Line 3");
        assertThat(count("settlement_reports")).isEqualTo(0);
        assertThat(status(id)).isEqualTo("PROCESSING"); // nothing was applied
        assertThat(balance("ada")).isEqualTo(850000);
    }

    @Test
    void tenThousandLinesWithSixHiddenProblems() throws Exception {
        // 10,000 payouts the bank confirmed, made straight in SQL so the test stays fast.
        jdbc.update("""
                INSERT INTO transfers (id, from_account, to_account, amount, currency, idempotency_key, status, bank_account)
                SELECT gen_random_uuid(), 'ada', 'bank_settlement', 100000 + g, 'NGN', 'bulk-' || g, 'SUCCESSFUL', '0123456789'
                FROM generate_series(1, 10000) g""");
        jdbc.update("UPDATE accounts SET balance = (SELECT sum(amount) FROM transfers) WHERE id = 'bank_settlement'");
        // Two of them never heard back from the bank.
        jdbc.update("UPDATE transfers SET status = 'PROCESSING' WHERE idempotency_key IN ('bulk-1', 'bulk-2')");

        StringBuilder file = new StringBuilder("reference,amount,status\n");
        Map<String, String> keyOf = new HashMap<>();
        for (Map<String, Object> t : jdbc.queryForList("SELECT id, amount, idempotency_key FROM transfers ORDER BY id")) {
            String key = (String) t.get("idempotency_key");
            keyOf.put(t.get("id").toString(), key);
            long amount = ((Number) t.get("amount")).longValue();
            String status = "SUCCESSFUL";
            switch (key) {
                case "bulk-2" -> status = "FAILED";  // stuck, and the bank says it failed: refund it
                case "bulk-3" -> amount += 1;        // off by one kobo
                case "bulk-4" -> { continue; }       // missing from the bank's report
                default -> { }
            }
            String row = t.get("id") + "," + BigDecimal.valueOf(amount, 2).toPlainString() + "," + status + "\n";
            file.append(row);
            if (key.equals("bulk-5")) {
                file.append(row);                    // listed twice
            }
        }
        String stranger = UUID.randomUUID().toString();
        file.append(stranger).append(",250.00,SUCCESSFUL\n"); // a payout we never made

        long start = System.nanoTime();
        JsonNode body = read(upload(file.toString()));
        long ms = (System.nanoTime() - start) / 1_000_000;
        System.out.printf("Reconciled %,d lines in %d ms%n", body.get("lines").asInt(), ms);

        assertThat(body.get("lines").asInt()).isEqualTo(10_001);
        assertThat(body.get("matched").asInt()).isEqualTo(9_995);
        assertThat(body.get("autoFixed").asInt()).isEqualTo(2);
        assertThat(body.get("needsReview").asInt()).isEqualTo(4);
        Map<String, String> found = new HashMap<>();
        breakTypes(body).forEach((id, type) -> found.put(keyOf.getOrDefault(id, "stranger"), type));
        assertThat(found).isEqualTo(Map.of(
                "bulk-1", "STUCK_PROCESSING",
                "bulk-2", "STUCK_PROCESSING",
                "bulk-3", "AMOUNT_MISMATCH",
                "bulk-4", "MISSING_AT_BANK",
                "bulk-5", "DUPLICATE_LINE",
                "stranger", "UNKNOWN_TO_US"));
        assertThat(jdbc.queryForObject("SELECT status FROM transfers WHERE idempotency_key = 'bulk-1'", String.class)).isEqualTo("SUCCESSFUL");
        assertThat(jdbc.queryForObject("SELECT status FROM transfers WHERE idempotency_key = 'bulk-2'", String.class)).isEqualTo("FAILED");
        assertThat(balance("ada")).isEqualTo(1000000 + 100002); // only bulk-2 came back
    }

    // --- helpers ---

    private String payout(long amount) throws Exception {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        String body = "{\"fromAccount\":\"ada\",\"bankAccount\":\"0123456789\",\"amount\":" + amount + "}";
        return read(http.postForEntity("/payouts", new HttpEntity<>(body, h), String.class)).get("id").asText();
    }

    /** The bank's webhook arrives, as on Day 5. */
    private String settled(String id, String bankStatus) throws Exception {
        webhook("evt-" + id, id, bankStatus);
        waitUntil(() -> bankStatus.equals(status(id)));
        return id;
    }

    private ResponseEntity<String> webhook(String eventId, String transferId, String status) {
        String body = "{\"eventId\":\"" + eventId + "\",\"transferId\":\"" + transferId + "\",\"status\":\"" + status + "\"}";
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Bank-Signature", inbox.sign(body));
        return http.postForEntity("/webhooks/bank", new HttpEntity<>(body, h), String.class);
    }

    private ResponseEntity<String> upload(String csv) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.parseMediaType("text/csv"));
        String today = LocalDate.now(ReconciliationService.LAGOS).toString();
        return http.postForEntity("/reconciliations?date=" + today, new HttpEntity<>(csv, h), String.class);
    }

    private static String report(String... lines) {
        return "reference,amount,status\n" + String.join("\n", lines) + "\n";
    }

    private static String line(String reference, String naira, String status) {
        return reference + "," + naira + "," + status;
    }

    private JsonNode read(ResponseEntity<String> r) throws Exception {
        return json.readTree(r.getBody());
    }

    private static Map<String, String> breakTypes(JsonNode report) {
        Map<String, String> types = new HashMap<>();
        report.get("breaks").forEach(b -> types.put(b.get("transferId").asText(), b.get("type").asText()));
        return types;
    }

    private static String note(JsonNode report, String transferId) {
        for (JsonNode b : report.get("breaks")) {
            if (b.get("transferId").asText().equals(transferId)) {
                return b.get("note").asText();
            }
        }
        throw new AssertionError("no break for " + transferId);
    }

    private List<ResponseEntity<String>> fire(List<Callable<ResponseEntity<String>>> calls) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
        for (Callable<ResponseEntity<String>> call : calls) {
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

    private int finishedEvents() {
        return jdbc.queryForObject("SELECT count(*) FROM webhook_events WHERE state IN ('PROCESSED', 'IGNORED')", Integer.class);
    }

    private long balance(String account) {
        return jdbc.queryForObject("SELECT balance FROM accounts WHERE id = ?", Long.class, account);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }
}
