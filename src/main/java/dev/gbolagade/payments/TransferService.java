package dev.gbolagade.payments;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A transfer that can be retried safely.
 *
 * Everything happens in ONE database transaction:
 *   1. Claim the Idempotency-Key (INSERT ... ON CONFLICT DO NOTHING).
 *   2. Lock both accounts in a fixed order (no deadlocks).
 *   3. Check balance, move money, write two ledger entries.
 *   4. Save the response against the key.
 *
 * If two requests with the same key arrive at the same time, Postgres makes the
 * second INSERT wait on the unique index until the first commits. It then sees
 * the key already exists and replays the saved response. Money moves once.
 *
 * If the server dies halfway, the whole transaction rolls back, the key is not
 * saved, and the client's retry runs the transfer fresh. Nothing half-done.
 */
@Service
public class TransferService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransferStateMachine stateMachine;

    public TransferService(JdbcTemplate jdbc, ObjectMapper json, TransferStateMachine stateMachine) {
        this.jdbc = jdbc;
        this.json = json;
        this.stateMachine = stateMachine;
    }

    @Transactional
    public StoredResponse transfer(String idempotencyKey, TransferRequest req) {
        String requestHash = sha256(req.canonical());

        // 1. Claim the key. Blocks if another in-flight transaction holds it.
        int claimed = jdbc.update(
                "INSERT INTO idempotency_keys (key, request_hash) VALUES (?, ?) ON CONFLICT (key) DO NOTHING",
                idempotencyKey, requestHash);

        if (claimed == 0) {
            return replay(idempotencyKey, requestHash);
        }

        StoredResponse response = execute(idempotencyKey, req);

        // 4. Save the answer so every retry gets exactly this.
        jdbc.update("UPDATE idempotency_keys SET response_status = ?, response_body = ? WHERE key = ?",
                response.status(), response.body(), idempotencyKey);
        return response;
    }

    private StoredResponse execute(String key, TransferRequest req) {
        if (req.fromAccount().equals(req.toAccount())) {
            return error(422, "same_account", "Cannot transfer to the same account");
        }

        // 2. Lock both rows, always in id order, so two opposite transfers can't deadlock.
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, balance, currency FROM accounts WHERE id IN (?, ?) ORDER BY id FOR UPDATE",
                req.fromAccount(), req.toAccount());
        if (rows.size() != 2) {
            return error(404, "account_not_found", "One or both accounts do not exist");
        }
        Map<String, Object> from = rows.stream().filter(r -> r.get("id").equals(req.fromAccount())).findFirst().orElseThrow();
        Map<String, Object> to = rows.stream().filter(r -> r.get("id").equals(req.toAccount())).findFirst().orElseThrow();

        String currency = req.currency() == null ? "NGN" : req.currency();
        if (!currency.equals(from.get("currency")) || !currency.equals(to.get("currency"))) {
            return error(422, "currency_mismatch", "Account currency does not match transfer currency");
        }

        long balance = ((Number) from.get("balance")).longValue();
        if (balance < req.amount()) {
            return error(422, "insufficient_funds", "Insufficient funds");
        }

        // 3. Move the money and record both sides.
        UUID transferId = UUID.randomUUID();
        jdbc.update("UPDATE accounts SET balance = balance - ? WHERE id = ?", req.amount(), req.fromAccount());
        jdbc.update("UPDATE accounts SET balance = balance + ? WHERE id = ?", req.amount(), req.toAccount());
        jdbc.update("INSERT INTO transfers (id, from_account, to_account, amount, currency, idempotency_key, status) VALUES (?, ?, ?, ?, ?, ?, ?)",
                transferId, req.fromAccount(), req.toAccount(), req.amount(), currency, key, TransferStatus.SUCCESSFUL.name());
        // Internal (ledger-to-ledger) transfers settle instantly. Bank payouts start at PROCESSING (see PayoutService).
        stateMachine.created(transferId, TransferStatus.SUCCESSFUL, "internal transfer settled");
        jdbc.update("INSERT INTO ledger_entries (transfer_id, account_id, direction, amount) VALUES (?, ?, 'DEBIT', ?), (?, ?, 'CREDIT', ?)",
                transferId, req.fromAccount(), req.amount(), transferId, req.toAccount(), req.amount());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", transferId.toString());
        body.put("status", "SUCCESSFUL");
        body.put("fromAccount", req.fromAccount());
        body.put("toAccount", req.toAccount());
        body.put("amount", req.amount());
        body.put("currency", currency);
        return new StoredResponse(201, toJson(body), false);
    }

    private StoredResponse replay(String key, String requestHash) {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT request_hash, response_status, response_body FROM idempotency_keys WHERE key = ?", key);
        if (!requestHash.equals(row.get("request_hash"))) {
            // Same key, different request: refuse rather than guess.
            return error(422, "idempotency_key_reused", "This Idempotency-Key was already used with a different request");
        }
        return new StoredResponse(((Number) row.get("response_status")).intValue(), (String) row.get("response_body"), true);
    }

    private StoredResponse error(int status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        body.put("message", message);
        return new StoredResponse(status, toJson(body), false);
    }

    private String toJson(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
