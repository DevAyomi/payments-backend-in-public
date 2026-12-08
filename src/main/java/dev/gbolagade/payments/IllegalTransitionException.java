package dev.gbolagade.payments;

import java.util.UUID;

/** A move the state machine doesn't allow, e.g. FAILED → SUCCESSFUL or REVERSED → REVERSED. Maps to 409 Conflict. */
public class IllegalTransitionException extends ApiException {

    public IllegalTransitionException(UUID transferId, TransferStatus from, TransferStatus to) {
        super(409, "illegal_transition",
                "Transfer " + transferId + " cannot move from " + from + " to " + to);
    }
}
