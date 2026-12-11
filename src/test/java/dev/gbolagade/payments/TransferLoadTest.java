package dev.gbolagade.payments;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Day 7: what happens when hundreds of people send money at the same moment?
 *
 * It takes a minute or two, so it only runs when you ask for it:
 *
 *   mvn test -Dtest=TransferLoadTest -Dload=true
 *
 * Each scenario fires real HTTP requests at POST /transfers from hundreds of virtual threads
 * (Java 21), and sends every 10th request twice with the same Idempotency-Key, like a phone
 * on a bad network. Then it checks that no money was created or lost:
 *
 *   - the total of all balances is exactly what we started with
 *   - every account's balance equals its starting balance plus its ledger credits minus its debits
 *   - every Idempotency-Key produced at most one transfer, including the ones sent twice
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=${TEST_DB_URL:jdbc:postgresql://localhost:5432/moniepoint_build_test}")
@EnabledIfSystemProperty(named = "load", matches = "true")
class TransferLoadTest {

    static final int ACCOUNTS = 1_000;
    static final long START = 1_000_000;                                       // NGN 10,000 each, in kobo
    static final int TRANSFERS = Integer.getInteger("load.transfers", 20_000);
    static final int CLIENTS = Integer.getInteger("load.clients", 500);

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @BeforeEach
    void seed() {
        jdbc.execute("TRUNCATE reconciliation_breaks, settlement_lines, settlement_reports, webhook_events, "
                + "transfer_events, ledger_entries, transfers, idempotency_keys, accounts");
        jdbc.update("INSERT INTO accounts (id, balance) SELECT 'acct-' || lpad(g::text, 4, '0'), ? FROM generate_series(1, ?) g",
                START, ACCOUNTS);
        jdbc.update("INSERT INTO accounts (id, balance) VALUES ('merchant', 0)");
    }

    /** People sending money to each other: random sender, random receiver. */
    @Test
    void everydayTraffic() throws Exception {
        Random rnd = new Random(7);
        Report r = fire("Everyday traffic", () -> {
            int a = rnd.nextInt(ACCOUNTS), b = (a + 1 + rnd.nextInt(ACCOUNTS - 1)) % ACCOUNTS;
            return new String[]{account(a), account(b)};
        });
        r.print();
        assertBooksBalance(r);
    }

    /** Market day: everyone pays the same merchant. */
    @Test
    void everyonePaysOneMerchant() throws Exception {
        Random rnd = new Random(7);
        Report r = fire("One busy merchant", () -> new String[]{account(rnd.nextInt(ACCOUNTS)), "merchant"});
        r.print();
        assertBooksBalance(r);
    }

    // --- the load generator ---

    record Report(String name, int transfers, int retries, int created, int rejected, int replayed, int errors,
                  double seconds, long[] latenciesMicros) {
        double perSecond() { return (created + rejected) / seconds; }
        long p(double q) { return latenciesMicros[Math.min(latenciesMicros.length - 1, (int) (q * latenciesMicros.length))] / 1000; }
        void print() {
            System.out.printf("%n=== %s ===%n%,d transfers (+%,d sent twice) from %d clients in %.1f s%n"
                            + "%,.0f transfers/s | p50 %d ms | p95 %d ms | p99 %d ms | max %d ms%n"
                            + "created %,d | rejected (not enough money) %,d | replayed retries %,d | errors %d%n",
                    name, transfers, retries, CLIENTS, seconds, perSecond(), p(0.50), p(0.95), p(0.99), p(1.0),
                    created, rejected, replayed, errors);
        }
    }

    private Report fire(String name, java.util.function.Supplier<String[]> route) throws Exception {
        URI uri = URI.create("http://localhost:" + port + "/transfers");
        Random amounts = new Random(42);
        Semaphore clients = new Semaphore(CLIENTS);
        int retries = TRANSFERS / 10;
        long[] latencies = new long[TRANSFERS + retries];
        AtomicInteger slot = new AtomicInteger(), created = new AtomicInteger(), rejected = new AtomicInteger(),
                replayed = new AtomicInteger(), errors = new AtomicInteger();
        AtomicLong firstError = new AtomicLong(-1);

        long started = System.nanoTime();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < TRANSFERS; i++) {
                String[] r = route.get();
                long amount = 100 + amounts.nextInt(9_901);                     // NGN 1 to NGN 100
                String key = "load-" + i;
                boolean sendTwice = i % 10 == 0;                                 // a phone on a bad network
                String body = "{\"fromAccount\":\"" + r[0] + "\",\"toAccount\":\"" + r[1] + "\",\"amount\":" + amount + ",\"currency\":\"NGN\"}";
                pool.submit(() -> {
                    clients.acquire();
                    try {
                        for (int attempt = 0; attempt < (sendTwice ? 2 : 1); attempt++) {
                            HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60))
                                    .header("Content-Type", "application/json").header("Idempotency-Key", key)
                                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
                            long t0 = System.nanoTime();
                            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
                            latencies[slot.getAndIncrement()] = (System.nanoTime() - t0) / 1000;
                            boolean replay = "true".equals(res.headers().firstValue("Idempotent-Replayed").orElse(""));
                            if (replay) replayed.incrementAndGet();
                            else if (res.statusCode() == 201) created.incrementAndGet();
                            else if (res.statusCode() == 422) rejected.incrementAndGet();
                            else { errors.incrementAndGet(); firstError.compareAndSet(-1, res.statusCode()); }
                        }
                    } finally {
                        clients.release();
                    }
                    return null;
                });
            }
        } // waits for every request to finish
        double seconds = (System.nanoTime() - started) / 1e9;

        long[] sorted = Arrays.copyOf(latencies, slot.get());
        Arrays.sort(sorted);
        if (firstError.get() != -1) System.out.println("first error status: " + firstError.get());
        return new Report(name, TRANSFERS, retries, created.get(), rejected.get(), replayed.get(), errors.get(), seconds, sorted);
    }

    // --- the checks: not a kobo created or lost ---

    private void assertBooksBalance(Report r) {
        assertThat(r.errors()).as("errors").isZero();
        assertThat(r.created() + r.rejected()).as("every transfer got an answer").isEqualTo(r.transfers());
        assertThat(r.replayed()).as("every retry was answered from the first result").isEqualTo(r.retries());

        long total = jdbc.queryForObject("SELECT sum(balance) FROM accounts", Long.class);
        assertThat(total).as("total money in the system").isEqualTo(ACCOUNTS * START);

        Integer wrong = jdbc.queryForObject("""
                SELECT count(*) FROM accounts a
                LEFT JOIN (SELECT account_id, sum(CASE direction WHEN 'CREDIT' THEN amount ELSE -amount END) AS net
                           FROM ledger_entries GROUP BY account_id) l ON l.account_id = a.id
                WHERE a.balance <> (CASE WHEN a.id = 'merchant' THEN 0 ELSE ? END) + coalesce(l.net, 0)
                """, Integer.class, START);
        assertThat(wrong).as("accounts whose balance doesn't match their ledger").isZero();

        Integer transfers = jdbc.queryForObject("SELECT count(*) FROM transfers", Integer.class);
        assertThat(transfers).as("one transfer per successful key, retries included").isEqualTo(r.created());
        System.out.printf("books: total NGN %,d unchanged | %,d accounts match their ledger to the kobo | %,d transfers for %,d keys%n",
                total / 100, ACCOUNTS + 1, transfers, r.transfers());
    }

    private static String account(int i) {
        return String.format("acct-%04d", i + 1);
    }
}
