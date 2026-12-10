package dev.gbolagade.payments;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Finishes a payout that is waiting at PROCESSING, using the bank's final answer.
 *
 *   SUCCESSFUL → the money has left. Nothing moves.
 *   FAILED     → the money comes back from bank_settlement to the sender.
 *
 * Two things call this: the webhook processor (Day 5), when the bank's message arrives,
 * and reconciliation (Day 6), when the message never arrived but the end-of-day report
 * has the answer. Both go through the same guarded state change, PROCESSING → FAILED,
 * so the refund happens once, whichever of them gets there first. The other one gets an
 * IllegalTransitionException and moves no money.
 */
@Component
public class PayoutSettlement {

    private final JdbcTemplate jdbc;
    private final TransferStateMachine stateMachine;

    public PayoutSettlement(JdbcTemplate jdbc, TransferStateMachine stateMachine) {
        this.jdbc = jdbc;
        this.stateMachine = stateMachine;
    }

    /** Must run inside the caller's transaction, so the status change and the refund commit together. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void settle(UUID transferId, TransferStatus outcome, String reason) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT from_account, amount FROM transfers WHERE id = ?", transferId);
        if (rows.isEmpty()) {
            throw new IllegalStateException("Transfer " + transferId + " not found yet");
        }

        // The Day 4 state machine decides whether this move makes sense. Only one caller can win it.
        stateMachine.transition(transferId, TransferStatus.PROCESSING, outcome, reason);

        if (outcome == TransferStatus.FAILED) {
            // The bank couldn't deliver it: give the money back, with both sides recorded.
            String sender = (String) rows.get(0).get("from_account");
            long amount = ((Number) rows.get(0).get("amount")).longValue();
            jdbc.queryForList("SELECT id FROM accounts WHERE id IN (?, ?) ORDER BY id FOR UPDATE", sender, PayoutService.SETTLEMENT);
            jdbc.update("UPDATE accounts SET balance = balance - ? WHERE id = ?", amount, PayoutService.SETTLEMENT);
            jdbc.update("UPDATE accounts SET balance = balance + ? WHERE id = ?", amount, sender);
            jdbc.update("INSERT INTO ledger_entries (transfer_id, account_id, direction, amount) VALUES (?, ?, 'DEBIT', ?), (?, ?, 'CREDIT', ?)",
                    transferId, PayoutService.SETTLEMENT, amount, transferId, sender, amount);
        }
    }
}
