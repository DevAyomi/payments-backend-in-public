package dev.gbolagade.payments;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
public class WebhookController {

    private final WebhookInbox inbox;
    private final PayoutService payouts;

    public WebhookController(WebhookInbox inbox, PayoutService payouts) {
        this.inbox = inbox;
        this.payouts = payouts;
    }

    /** Send money to another bank. Answers 202: the bank decides later. */
    @PostMapping("/payouts")
    public ResponseEntity<Map<String, Object>> payout(
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody PayoutRequest req) {
        if (key == null || key.isBlank()) {
            throw new ApiException(400, "missing_idempotency_key", "Idempotency-Key header is required");
        }
        return ResponseEntity.accepted().body(payouts.create(key, req.fromAccount(), req.bankAccount(), req.amount()));
    }

    /**
     * The bank calls this. We check the signature, store the event, and answer fast.
     * The real work happens in WebhookProcessor, so a slow database never makes the bank retry.
     */
    @PostMapping("/webhooks/bank")
    public ResponseEntity<Map<String, String>> receive(
            @RequestHeader(value = "X-Bank-Signature", required = false) String signature,
            @RequestBody String rawBody) {
        boolean isNew = inbox.accept(rawBody, signature);
        return isNew
                ? ResponseEntity.accepted().body(Map.of("result", "accepted"))
                : ResponseEntity.ok(Map.of("result", "duplicate"));
    }

    /** The dead-letter queue: events that kept failing and need a human. */
    @GetMapping("/webhooks/dead")
    public List<Map<String, Object>> dead() {
        return inbox.dead();
    }

    /** Put a dead event back in the queue after the cause is fixed. */
    @PostMapping("/webhooks/{eventId}/replay")
    public Map<String, String> replay(@PathVariable String eventId) {
        inbox.replay(eventId);
        return Map.of("result", "queued", "eventId", eventId);
    }

    public record PayoutRequest(String fromAccount, String bankAccount, long amount) {}
}
