package dev.gbolagade.payments;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * The life of a transfer.
 *
 * <pre>
 *   PENDING ──► PROCESSING ──► SUCCESSFUL ──► REVERSED
 *      │             │
 *      └─────────────┴──────► FAILED
 * </pre>
 *
 * Every move not listed here is illegal. A FAILED transfer can never become
 * SUCCESSFUL, and a REVERSED one can never be reversed again (no double refunds).
 */
public enum TransferStatus {
    PENDING,
    PROCESSING,
    SUCCESSFUL,
    FAILED,
    REVERSED;

    private static final Map<TransferStatus, Set<TransferStatus>> ALLOWED = Map.of(
            PENDING,    EnumSet.of(PROCESSING, FAILED),
            PROCESSING, EnumSet.of(SUCCESSFUL, FAILED),
            SUCCESSFUL, EnumSet.of(REVERSED),
            FAILED,     EnumSet.noneOf(TransferStatus.class),
            REVERSED,   EnumSet.noneOf(TransferStatus.class));

    public boolean canMoveTo(TransferStatus next) {
        return ALLOWED.get(this).contains(next);
    }

    public boolean isFinal() {
        return ALLOWED.get(this).isEmpty();
    }
}
