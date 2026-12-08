package dev.gbolagade.payments;

/** The exact HTTP response we sent the first time, so retries get the same answer. */
public record StoredResponse(int status, String body, boolean replayed) {
}
