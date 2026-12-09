package dev.gbolagade.payments;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Step one of handling a bank webhook: prove it came from the bank, then write it down.
 *
 *   1. Check the HMAC-SHA256 signature over the raw body. Anyone can call a public URL.
 *   2. INSERT ... ON CONFLICT (event_id) DO NOTHING. Banks resend the same event when they
 *      don't hear back in time, so the second copy must change nothing.
 *
 * Nothing about the transfer changes here. That is WebhookProcessor's job.
 */
@Component
public class WebhookInbox {

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final byte[] secret;

    public WebhookInbox(JdbcTemplate jdbc, ObjectMapper json, @Value("${webhooks.secret}") String secret) {
        this.jdbc = jdbc;
        this.json = json;
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    /** @return true if this is the first time we've seen the event, false for a resend. */
    public boolean accept(String rawBody, String signature) {
        if (signature == null || !MessageDigest.isEqual(
                sign(rawBody).getBytes(StandardCharsets.UTF_8), signature.toLowerCase().getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(403, "bad_signature", "Webhook signature does not match");
        }

        JsonNode event;
        UUID transferId;
        try {
            event = json.readTree(rawBody);
            transferId = UUID.fromString(event.path("transferId").asText());
        } catch (Exception e) {
            throw new ApiException(400, "bad_payload", "Expected {eventId, transferId, status}");
        }
        String eventId = event.path("eventId").asText("");
        String status = event.path("status").asText("");
        if (eventId.isBlank() || !(status.equals("SUCCESSFUL") || status.equals("FAILED"))) {
            throw new ApiException(400, "bad_payload", "Expected {eventId, transferId, status: SUCCESSFUL|FAILED}");
        }

        int inserted = jdbc.update(
                "INSERT INTO webhook_events (event_id, transfer_id, status, payload) VALUES (?, ?, ?, ?) ON CONFLICT (event_id) DO NOTHING",
                eventId, transferId, status, rawBody);
        return inserted == 1;
    }

    public List<Map<String, Object>> dead() {
        return jdbc.queryForList(
                "SELECT event_id AS \"eventId\", transfer_id AS \"transferId\", status, attempts, last_error AS \"lastError\", received_at AS \"receivedAt\" "
                        + "FROM webhook_events WHERE state = 'DEAD' ORDER BY received_at");
    }

    public void replay(String eventId) {
        int updated = jdbc.update(
                "UPDATE webhook_events SET state = 'RECEIVED', attempts = 0, next_attempt_at = now(), last_error = NULL "
                        + "WHERE event_id = ? AND state = 'DEAD'", eventId);
        if (updated == 0) {
            throw new ApiException(404, "not_in_dead_letter_queue", "No dead event with id " + eventId);
        }
    }

    /** What the bank does on its side: hex(HMAC-SHA256(secret, body)). */
    public String sign(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
