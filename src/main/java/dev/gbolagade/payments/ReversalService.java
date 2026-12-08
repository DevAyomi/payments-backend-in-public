package dev.gbolagade.payments;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Refunds a successful transfer exactly once.
 *
 * In ONE database transaction:
 *   1. Claim the reversal: SUCCESSFUL → REVERSED through the state machine.
 *      A second (or fiftieth) concurrent request loses here and gets 409.
 *   2. Lock both accounts in id order (same rule as Day 3, so no deadlocks).
 *   3. Check the receiver still has the money.
 *   4. Move it back and write the opposite ledger entries.
 *
 * If step 3 fails, the exception rolls back step 1 too: the transfer stays SUCCESSFUL.
 */
@Service
public class ReversalService {

    private final JdbcTemplate jdbc;
    private final TransferStateMachine stateMachine;

    public ReversalService(JdbcTemplate jdbc, TransferStateMachine stateMachine) {
        this.jdbc = jdbc;
        this.stateMachine = stateMachine;
    }

    @Transactional
    public Map<String, Object> reverse(UUID transferId, String reason) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT from_account, to_account, amount FROM transfers WHERE id = ?", transferId);
        if (rows.isEmpty()) {
            throw new ApiException(404, "transfer_not_found", "No transfer with id " + transferId);
        }
        String sender = (String) rows.get(0).get("from_account");
        String receiver = (String) rows.get(0).get("to_account");
        long amount = ((Number) rows.get(0).get("amount")).longValue();

        // 1. Only one caller can win this move.
        stateMachine.transition(transferId, TransferStatus.SUCCESSFUL, TransferStatus.REVERSED,
                reason == null || reason.isBlank() ? "reversal requested" : reason);

        // 2. Lock both accounts in a fixed order.
        List<Map<String, Object>> accounts = jdbc.queryForList(
                "SELECT id, balance FROM accounts WHERE id IN (?, ?) ORDER BY id FOR UPDATE", sender, receiver);
        long receiverBalance = accounts.stream()
                .filter(a -> a.get("id").equals(receiver))
                .map(a -> ((Number) a.get("balance")).longValue())
                .findFirst().orElseThrow();

        // 3. The receiver may have already spent it.
        if (receiverBalance < amount) {
            throw new ApiException(422, "insufficient_funds_for_reversal",
                    "Receiver " + receiver + " no longer holds the funds; transfer stays SUCCESSFUL");
        }

        // 4. Money goes back the way it came, with both sides recorded.
        jdbc.update("UPDATE accounts SET balance = balance - ? WHERE id = ?", amount, receiver);
        jdbc.update("UPDATE accounts SET balance = balance + ? WHERE id = ?", amount, sender);
        jdbc.update("INSERT INTO ledger_entries (transfer_id, account_id, direction, amount) VALUES (?, ?, 'DEBIT', ?), (?, ?, 'CREDIT', ?)",
                transferId, receiver, amount, transferId, sender, amount);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", transferId.toString());
        body.put("status", TransferStatus.REVERSED.name());
        body.put("refunded", amount);
        body.put("to", sender);
        return body;
    }

    /** The transfer and every status change it went through, oldest first. */
    @Transactional(readOnly = true)
    public Map<String, Object> history(UUID transferId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, from_account, to_account, amount, currency, status FROM transfers WHERE id = ?", transferId);
        if (rows.isEmpty()) {
            throw new ApiException(404, "transfer_not_found", "No transfer with id " + transferId);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        Map<String, Object> t = rows.get(0);
        body.put("id", t.get("id").toString());
        body.put("fromAccount", t.get("from_account"));
        body.put("toAccount", t.get("to_account"));
        body.put("amount", t.get("amount"));
        body.put("currency", t.get("currency"));
        body.put("status", t.get("status"));
        body.put("events", jdbc.queryForList(
                "SELECT from_status AS \"from\", to_status AS \"to\", reason, created_at AS \"at\" FROM transfer_events WHERE transfer_id = ? ORDER BY id",
                transferId));
        return body;
    }
}
