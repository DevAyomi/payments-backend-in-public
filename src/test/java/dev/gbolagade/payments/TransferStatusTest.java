package dev.gbolagade.payments;

import org.junit.jupiter.api.Test;

import static dev.gbolagade.payments.TransferStatus.*;
import static org.assertj.core.api.Assertions.assertThat;

/** The rules of the state machine, with no database involved. */
class TransferStatusTest {

    @Test
    void theHappyPathIsAllowed() {
        assertThat(PENDING.canMoveTo(PROCESSING)).isTrue();
        assertThat(PROCESSING.canMoveTo(SUCCESSFUL)).isTrue();
        assertThat(SUCCESSFUL.canMoveTo(REVERSED)).isTrue();
    }

    @Test
    void failuresAreAllowedBeforeTheMoneyLands() {
        assertThat(PENDING.canMoveTo(FAILED)).isTrue();
        assertThat(PROCESSING.canMoveTo(FAILED)).isTrue();
    }

    @Test
    void aFailedTransferCanNeverBePaidOut() {
        for (TransferStatus next : TransferStatus.values()) {
            assertThat(FAILED.canMoveTo(next)).as("FAILED -> " + next).isFalse();
        }
    }

    @Test
    void aReversedTransferCanNeverBeRefundedAgain() {
        for (TransferStatus next : TransferStatus.values()) {
            assertThat(REVERSED.canMoveTo(next)).as("REVERSED -> " + next).isFalse();
        }
    }

    @Test
    void noGoingBackwards() {
        assertThat(SUCCESSFUL.canMoveTo(PROCESSING)).isFalse();
        assertThat(SUCCESSFUL.canMoveTo(FAILED)).isFalse();
        assertThat(PROCESSING.canMoveTo(PENDING)).isFalse();
        assertThat(PENDING.canMoveTo(SUCCESSFUL)).isFalse(); // must go through PROCESSING
    }

    @Test
    void finalStates() {
        assertThat(FAILED.isFinal()).isTrue();
        assertThat(REVERSED.isFinal()).isTrue();
        assertThat(SUCCESSFUL.isFinal()).isFalse();
    }
}
