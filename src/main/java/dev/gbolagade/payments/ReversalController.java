package dev.gbolagade.payments;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/transfers")
public class ReversalController {

    private final ReversalService reversals;

    public ReversalController(ReversalService reversals) {
        this.reversals = reversals;
    }

    /** POST /transfers/{id}/reverse  {"reason": "customer dispute"} */
    @PostMapping("/{id}/reverse")
    public ResponseEntity<Map<String, Object>> reverse(@PathVariable UUID id,
                                                       @RequestBody(required = false) Map<String, String> body) {
        String reason = body == null ? null : body.get("reason");
        return ResponseEntity.ok(reversals.reverse(id, reason));
    }

    /** GET /transfers/{id}: the transfer and every status change, oldest first. */
    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable UUID id) {
        return ResponseEntity.ok(reversals.history(id));
    }
}
