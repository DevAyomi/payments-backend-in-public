package dev.gbolagade.payments;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Step two: apply stored bank events to transfers, one at a time, safely.
 *
 * Each event is claimed with SELECT ... FOR UPDATE SKIP LOCKED, so you can run many
 * workers (or many app instances) and no two will ever handle the same event.
 *
 * What can happen to an event:
 *   PROCESSED : the state machine allowed the move (PROCESSING → SUCCESSFUL or FAILED).
 *   IGNORED   : the move makes no sense, e.g. FAILED for a transfer already SUCCESSFUL.
 *               Retrying won't change the answer, so we record why and stop.
 *   retried   : something temporary went wrong, e.g. the event arrived before the transfer
 *               was saved. Try again later, waiting longer each time (exponential backoff).
 *   DEAD      : still failing after max attempts. Parked in the dead-letter queue for a human.
 */
@Component
public class WebhookProcessor {

    private static final Logger log = LoggerFactory.getLogger(WebhookProcessor.class);

    private final JdbcTemplate jdbc;
    private final PayoutSettlement settlement;
    private final TransactionTemplate tx;
    private final TransactionTemplate savepoint;
    private final int maxAttempts;
    private final long backoffMs;

    public WebhookProcessor(JdbcTemplate jdbc, PayoutSettlement settlement, PlatformTransactionManager txManager,
                            @Value("${webhooks.max-attempts:5}") int maxAttempts,
                            @Value("${webhooks.backoff-ms:1000}") long backoffMs) {
        this.jdbc = jdbc;
        this.settlement = settlement;
        this.tx = new TransactionTemplate(txManager);
        this.savepoint = new TransactionTemplate(txManager);
        this.savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        this.maxAttempts = maxAttempts;
        this.backoffMs = backoffMs;
    }

    @Scheduled(fixedDelayString = "${webhooks.poll-ms:500}")
    public void drain() {
        for (int i = 0; i < 50 && processNext(); i++) {
            // keep going while there is due work, up to 50 per tick
        }
    }

    /** @return true if an event was handled, false if nothing was due. */
    public boolean processNext() {
        Boolean handled = tx.execute(status -> {
            List<Map<String, Object>> due = jdbc.queryForList(
                    "SELECT event_id, transfer_id, status, attempts FROM webhook_events "
                            + "WHERE state = 'RECEIVED' AND next_attempt_at <= now() "
                            + "ORDER BY received_at LIMIT 1 FOR UPDATE SKIP LOCKED");
            if (due.isEmpty()) {
                return false;
            }
            Map<String, Object> e = due.get(0);
            String eventId = (String) e.get("event_id");
            UUID transferId = (UUID) e.get("transfer_id");
            TransferStatus target = TransferStatus.valueOf((String) e.get("status"));
            int attempts = ((Number) e.get("attempts")).intValue() + 1;

            try {
                // A savepoint: if applying fails, only its changes roll back, and we can still record the failure.
                // PayoutSettlement is shared with Day 6 reconciliation, so a refund happens once whichever path gets there first.
                savepoint.executeWithoutResult(s -> settlement.settle(transferId, target, "bank event " + eventId));
                jdbc.update("UPDATE webhook_events SET state = 'PROCESSED', attempts = ?, processed_at = now(), last_error = NULL WHERE event_id = ?",
                        attempts, eventId);
            } catch (IllegalTransitionException ex) {
                jdbc.update("UPDATE webhook_events SET state = 'IGNORED', attempts = ?, processed_at = now(), last_error = ? WHERE event_id = ?",
                        attempts, ex.getMessage(), eventId);
                log.warn("Ignored bank event {}: {}", eventId, ex.getMessage());
            } catch (RuntimeException ex) {
                if (attempts >= maxAttempts) {
                    jdbc.update("UPDATE webhook_events SET state = 'DEAD', attempts = ?, last_error = ? WHERE event_id = ?",
                            attempts, ex.getMessage(), eventId);
                    log.error("Bank event {} moved to dead-letter queue after {} attempts: {}", eventId, attempts, ex.getMessage());
                } else {
                    long waitMs = backoffMs * (1L << (attempts - 1)); // 1x, 2x, 4x, 8x ...
                    jdbc.update("UPDATE webhook_events SET attempts = ?, last_error = ?, "
                                    + "next_attempt_at = now() + (? * interval '1 millisecond') WHERE event_id = ?",
                            attempts, ex.getMessage(), waitMs, eventId);
                }
            }
            return true;
        });
        return Boolean.TRUE.equals(handled);
    }
}
