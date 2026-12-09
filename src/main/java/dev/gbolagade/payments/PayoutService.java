package dev.gbolagade.payments;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Sends money to an account at another bank.
 *
 * Unlike an internal transfer, we can't finish this ourselves. We take the money from
 * the sender, park it in the bank_settlement account, and mark the transfer PROCESSING.
 * The bank tells us later, by webhook, whether it went through.
 *
 *   SUCCESSFUL → the money has left; it stays out of the sender's account.
 *   FAILED     → the money comes back from bank_settlement to the sender.
 */
@Service
public class PayoutService {

    static final String SETTLEMENT = "bank_settlement";

    private final JdbcTemplate jdbc;
    private final TransferStateMachine stateMachine;

    public PayoutService(JdbcTemplate jdbc, TransferStateMachine stateMachine) {
        this.jdbc = jdbc;
        this.stateMachine = stateMachine;
    }

    @Transactional
    public Map<String, Object> create(String idempotencyKey, String fromAccount, String bankAccount, long amount) {
        if (amount <= 0) {
            throw new ApiException(422, "invalid_amount", "Amount must be positive");
        }

        // Same key twice → same payout, money moves once (the Day 3 rule).
        // The advisory lock makes two concurrent requests with one key take turns.
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtext(?))", idempotencyKey);
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT id FROM transfers WHERE idempotency_key = ?", idempotencyKey);
        if (!existing.isEmpty()) {
            return body((UUID) existing.get(0).get("id"), fromAccount, bankAccount, amount, currentStatus((UUID) existing.get(0).get("id")));
        }

        // Lock sender and settlement in id order, same as every other money move.
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, balance FROM accounts WHERE id IN (?, ?) ORDER BY id FOR UPDATE", fromAccount, SETTLEMENT);
        long balance = rows.stream().filter(r -> r.get("id").equals(fromAccount))
                .map(r -> ((Number) r.get("balance")).longValue()).findFirst()
                .orElseThrow(() -> new ApiException(404, "account_not_found", "No account " + fromAccount));
        if (balance < amount) {
            throw new ApiException(422, "insufficient_funds", "Insufficient funds");
        }

        UUID id = UUID.randomUUID();
        jdbc.update("UPDATE accounts SET balance = balance - ? WHERE id = ?", amount, fromAccount);
        jdbc.update("UPDATE accounts SET balance = balance + ? WHERE id = ?", amount, SETTLEMENT);
        jdbc.update("INSERT INTO transfers (id, from_account, to_account, amount, currency, idempotency_key, status, bank_account) "
                        + "VALUES (?, ?, ?, ?, 'NGN', ?, ?, ?)",
                id, fromAccount, SETTLEMENT, amount, idempotencyKey, TransferStatus.PROCESSING.name(), bankAccount);
        stateMachine.created(id, TransferStatus.PROCESSING, "sent to bank, waiting for confirmation");
        jdbc.update("INSERT INTO ledger_entries (transfer_id, account_id, direction, amount) VALUES (?, ?, 'DEBIT', ?), (?, ?, 'CREDIT', ?)",
                id, fromAccount, amount, id, SETTLEMENT, amount);

        return body(id, fromAccount, bankAccount, amount, TransferStatus.PROCESSING.name());
    }

    private String currentStatus(UUID id) {
        return jdbc.queryForObject("SELECT status FROM transfers WHERE id = ?", String.class, id);
    }

    private static Map<String, Object> body(UUID id, String from, String bankAccount, long amount, String status) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("id", id.toString());
        b.put("status", status);
        b.put("fromAccount", from);
        b.put("bankAccount", bankAccount);
        b.put("amount", amount);
        return b;
    }
}
