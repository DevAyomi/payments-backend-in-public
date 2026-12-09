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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=${TEST_DB_URL:jdbc:postgresql://localhost:5432/moniepoint_build_test}")
class TransferReversalTest {

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @BeforeEach
    void seed() {
        jdbc.execute("TRUNCATE webhook_events, transfer_events, ledger_entries, transfers, idempotency_keys, accounts");
        jdbc.update("INSERT INTO accounts (id, balance) VALUES ('ada', 1000000), ('bayo', 0), ('chidi', 0)"); // ada: NGN 10,000
    }

    @Test
    void aReversalRefundsTheSenderAndIsRecorded() throws Exception {
        String id = transfer("ada", "bayo", 150000); // NGN 1,500

        ResponseEntity<String> r = reverse(id);

        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(balance("ada")).isEqualTo(1000000);
        assertThat(balance("bayo")).isEqualTo(0);
        assertThat(status(id)).isEqualTo("REVERSED");
        assertThat(count("ledger_entries")).isEqualTo(4); // debit+credit, then the opposite pair
        assertThat(events(id)).containsExactly("null->SUCCESSFUL", "SUCCESSFUL->REVERSED");
    }

    @Test
    void aSecondReversalIsRefused() throws Exception {
        String id = transfer("ada", "bayo", 150000);
        reverse(id);

        ResponseEntity<String> again = reverse(id);

        assertThat(again.getStatusCode().value()).isEqualTo(409);
        assertThat(again.getBody()).contains("illegal_transition").contains("REVERSED");
        assertThat(balance("ada")).isEqualTo(1000000); // not 1,150,000
        assertThat(count("ledger_entries")).isEqualTo(4);
    }

    @Test
    void fiftyReversalsAtTheSameInstantRefundExactlyOnce() throws Exception {
        String id = transfer("ada", "bayo", 150000);

        List<ResponseEntity<String>> responses = fire(50, () -> reverse(id));

        long ok = responses.stream().filter(r -> r.getStatusCode().value() == 200).count();
        long conflict = responses.stream().filter(r -> r.getStatusCode().value() == 409).count();
        assertThat(ok).isEqualTo(1);
        assertThat(conflict).isEqualTo(49);
        assertThat(balance("ada")).isEqualTo(1000000);
        assertThat(balance("bayo")).isEqualTo(0);
        assertThat(count("ledger_entries")).isEqualTo(4);
        assertThat(events(id)).containsExactly("null->SUCCESSFUL", "SUCCESSFUL->REVERSED");
    }

    @Test
    void noReversalIfTheReceiverAlreadySpentTheMoney() throws Exception {
        String id = transfer("ada", "bayo", 150000);
        transfer("bayo", "chidi", 150000); // bayo spends it

        ResponseEntity<String> r = reverse(id);

        assertThat(r.getStatusCode().value()).isEqualTo(422);
        assertThat(r.getBody()).contains("insufficient_funds_for_reversal");
        assertThat(status(id)).isEqualTo("SUCCESSFUL"); // the claim was rolled back with everything else
        assertThat(events(id)).containsExactly("null->SUCCESSFUL");
        assertThat(balance("ada")).isEqualTo(850000);
    }

    @Test
    void unknownTransferIs404() {
        ResponseEntity<String> r = reverse(UUID.randomUUID().toString());
        assertThat(r.getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void historyShowsEveryStatusChange() throws Exception {
        String id = transfer("ada", "bayo", 150000);
        reverse(id);

        JsonNode body = json.readTree(http.getForEntity("/transfers/" + id, String.class).getBody());

        assertThat(body.get("status").asText()).isEqualTo("REVERSED");
        assertThat(body.get("events")).hasSize(2);
        assertThat(body.get("events").get(1).get("to").asText()).isEqualTo("REVERSED");
    }

    // --- helpers ---

    private String transfer(String from, String to, long amount) throws Exception {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        String body = "{\"fromAccount\":\"" + from + "\",\"toAccount\":\"" + to + "\",\"amount\":" + amount + ",\"currency\":\"NGN\"}";
        ResponseEntity<String> r = http.postForEntity("/transfers", new HttpEntity<>(body, h), String.class);
        assertThat(r.getStatusCode().value()).isEqualTo(201);
        return json.readTree(r.getBody()).get("id").asText();
    }

    private ResponseEntity<String> reverse(String id) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return http.postForEntity("/transfers/" + id + "/reverse",
                new HttpEntity<>("{\"reason\":\"customer dispute\"}", h), String.class);
    }

    private List<ResponseEntity<String>> fire(int n, java.util.concurrent.Callable<ResponseEntity<String>> call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                return call.call();
            }));
        }
        start.countDown(); // release all threads at once
        List<ResponseEntity<String>> out = new ArrayList<>();
        for (Future<ResponseEntity<String>> f : futures) out.add(f.get());
        pool.shutdown();
        return out;
    }

    private long balance(String id) {
        return jdbc.queryForObject("SELECT balance FROM accounts WHERE id = ?", Long.class, id);
    }

    private String status(String id) {
        return jdbc.queryForObject("SELECT status FROM transfers WHERE id = ?::uuid", String.class, id);
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private List<String> events(String id) {
        return jdbc.queryForList(
                "SELECT coalesce(from_status, 'null') || '->' || to_status FROM transfer_events WHERE transfer_id = ?::uuid ORDER BY id",
                String.class, id);
    }
}
