package dev.gbolagade.payments;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

/** amount is in kobo (minor units): 150000 = NGN 1,500.00 */
public record TransferRequest(
        @NotBlank String fromAccount,
        @NotBlank String toAccount,
        @Positive long amount,
        @Pattern(regexp = "[A-Z]{3}") String currency
) {
    /** Canonical form used to detect a key being reused with a different body. */
    String canonical() {
        return fromAccount + "|" + toAccount + "|" + amount + "|" + currency;
    }
}
