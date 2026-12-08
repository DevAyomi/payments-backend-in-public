package dev.gbolagade.payments;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * The only place a transfer's status changes.
 *
 * The status is changed with a guarded UPDATE:
 *
 *   UPDATE transfers SET status = 'REVERSED' WHERE id = ? AND status = 'SUCCESSFUL'
 *
 * If two workers try the same move at the same moment, Postgres lets one update the
 * row; the other waits for the row lock, re-checks the WHERE clause, finds the status
 * already changed, and updates 0 rows. Exactly one winner, no matter how many try.
 */
@Component
public class TransferStateMachine {

    private final JdbcTemplate jdbc;

    public TransferStateMachine(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Must run inside the caller's transaction, so the status change and its side effects commit together. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void transition(UUID transferId, TransferStatus from, TransferStatus to, String reason) {
        if (!from.canMoveTo(to)) {
            throw new IllegalTransitionException(transferId, from, to);
        }

        int updated = jdbc.update(
                "UPDATE transfers SET status = ?, updated_at = now() WHERE id = ? AND status = ?",
                to.name(), transferId, from.name());

        if (updated == 0) {
            // Someone else moved it first, or it was never in `from`. Report what it actually is.
            TransferStatus current = currentStatus(transferId);
            throw new IllegalTransitionException(transferId, current, to);
        }

        jdbc.update("INSERT INTO transfer_events (transfer_id, from_status, to_status, reason) VALUES (?, ?, ?, ?)",
                transferId, from.name(), to.name(), reason);
    }

    /** Records a brand-new transfer's first status. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void created(UUID transferId, TransferStatus initial, String reason) {
        jdbc.update("INSERT INTO transfer_events (transfer_id, from_status, to_status, reason) VALUES (?, NULL, ?, ?)",
                transferId, initial.name(), reason);
    }

    private TransferStatus currentStatus(UUID transferId) {
        String s = jdbc.query("SELECT status FROM transfers WHERE id = ?",
                rs -> rs.next() ? rs.getString(1) : null, transferId);
        if (s == null) {
            throw new ApiException(404, "transfer_not_found", "No transfer with id " + transferId);
        }
        return TransferStatus.valueOf(s);
    }
}
