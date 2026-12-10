package dev.gbolagade.payments;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.Map;

@RestController
@RequestMapping("/reconciliations")
public class ReconciliationController {

    private final ReconciliationService service;

    public ReconciliationController(ReconciliationService service) {
        this.service = service;
    }

    /**
     * Upload the bank's end-of-day report (CSV: reference,amount,status) for one business day.
     * 201 with the result the first time; 200 with the same result if this exact file was already reconciled.
     */
    @PostMapping(consumes = "text/csv")
    public ResponseEntity<Map<String, Object>> upload(
            @RequestParam("date") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestBody String csv) {
        ReconciliationService.Result result = service.reconcile(date, csv);
        return ResponseEntity.status(result.replayed() ? 200 : 201)
                .header("Idempotent-Replayed", String.valueOf(result.replayed()))
                .body(result.report());
    }

    /** A past run: the totals, and every break with what was done about it. */
    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable long id) {
        return service.report(id);
    }
}
