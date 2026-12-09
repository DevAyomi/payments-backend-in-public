package dev.gbolagade.payments;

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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=${TEST_DB_URL:jdbc:postgresql://localhost:5432/moniepoint_build_test}")
class TransferIdempotencyTest {

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void seed() {
        jdbc.execute("TRUNCATE webhook_events, transfer_events, ledger_entries, transfers, idempotency_keys, accounts");
        jdbc.update("INSERT INTO accounts (id, balance) VALUES ('ada', 1000000), ('bayo', 0)"); // ada: NGN 10,000
    }

    @Test
    void fiftyRetriesAtTheSameTimeMoveMoneyOnce() throws Exception {
        String key = UUID.randomUUID().toString();
        List<ResponseEntity<String>> responses = fire(50, i -> key, 150000); // NGN 1,500

        assertThat(responses).allMatch(r -> r.getStatusCode().value() == 201);
        Set<String> bodies = responses.stream().map(ResponseEntity::getBody).collect(Collectors.toSet());
        assertThat(bodies).hasSize(1); // every caller got the same transfer id
        assertThat(responses.stream().filter(r -> "false".equals(r.getHeaders().getFirst("Idempotent-Replayed")))).hasSize(1);

        assertThat(balance("ada")).isEqualTo(850000);
        assertThat(balance("bayo")).isEqualTo(150000);
        assertThat(count("transfers")).isEqualTo(1);
        assertThat(count("ledger_entries")).isEqualTo(2);
    }

    @Test
    void sameKeyWithDifferentBodyIsRejected() {
        String key = UUID.randomUUID().toString();
        assertThat(post(key, 100).getStatusCode().value()).isEqualTo(201);
        ResponseEntity<String> second = post(key, 999);
        assertThat(second.getStatusCode().value()).isEqualTo(422);
        assertThat(second.getBody()).contains("idempotency_key_reused");
        assertThat(balance("ada")).isEqualTo(1000000 - 100);
    }

    @Test
    void insufficientFundsIsRememberedToo() {
        String key = UUID.randomUUID().toString();
        assertThat(post(key, 5000000).getStatusCode().value()).isEqualTo(422);
        ResponseEntity<String> retry = post(key, 5000000);
        assertThat(retry.getStatusCode().value()).isEqualTo(422);
        assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(balance("ada")).isEqualTo(1000000);
    }

    @Test
    void racingDifferentTransfersNeverOverdraw() throws Exception {
        // 50 different transfers of NGN 1,000 against a NGN 10,000 balance: exactly 10 can succeed.
        List<ResponseEntity<String>> responses = fire(50, i -> "race-" + i, 100000);

        long ok = responses.stream().filter(r -> r.getStatusCode().value() == 201).count();
        assertThat(ok).isEqualTo(10);
        assertThat(balance("ada")).isEqualTo(0);
        assertThat(balance("bayo")).isEqualTo(1000000);
    }

    @Test
    void missingKeyIsRefused() {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> r = http.postForEntity("/transfers",
                new HttpEntity<>("{\"fromAccount\":\"ada\",\"toAccount\":\"bayo\",\"amount\":100,\"currency\":\"NGN\"}", h), String.class);
        assertThat(r.getStatusCode().value()).isEqualTo(400);
    }

    // --- helpers ---

    private List<ResponseEntity<String>> fire(int n, java.util.function.IntFunction<String> keyFor, long amount) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int idx = i;
            futures.add(pool.submit(() -> {
                start.await();
                return post(keyFor.apply(idx), amount);
            }));
        }
        start.countDown(); // release all threads at once
        List<ResponseEntity<String>> out = new ArrayList<>();
        for (Future<ResponseEntity<String>> f : futures) out.add(f.get());
        pool.shutdown();
        return out;
    }

    private ResponseEntity<String> post(String key, long amount) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("Idempotency-Key", key);
        String body = "{\"fromAccount\":\"ada\",\"toAccount\":\"bayo\",\"amount\":" + amount + ",\"currency\":\"NGN\"}";
        return http.postForEntity("/transfers", new HttpEntity<>(body, h), String.class);
    }

    private long balance(String id) {
        return jdbc.queryForObject("SELECT balance FROM accounts WHERE id = ?", Long.class, id);
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }
}
