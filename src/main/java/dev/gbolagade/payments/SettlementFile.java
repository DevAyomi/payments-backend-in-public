package dev.gbolagade.payments;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Reads the bank's end-of-day report, a CSV file:
 *
 *   reference,amount,status
 *   0b4f6c1e-5a7d-4c1e-9f61-3b2a8d7e4c10,1500.00,SUCCESSFUL
 *
 * The amount is in naira, the way banks send it. We turn it into kobo with BigDecimal, never
 * double: 0.1 + 0.2 is 0.30000000000000004 in floating point, and money has to add up exactly.
 *
 * One bad line rejects the whole file. Reconciling half a report is worse than not reconciling.
 */
final class SettlementFile {

    record Line(int lineNo, UUID reference, long amount, String status) {}

    private SettlementFile() {}

    static List<Line> parse(String csv) {
        List<Line> lines = new ArrayList<>();
        String[] rows = csv.split("\\R");
        for (int i = 0; i < rows.length; i++) {
            int lineNo = i + 1;
            String row = rows[i].strip();
            if (row.isEmpty() || (lineNo == 1 && row.startsWith("reference"))) {
                continue; // a blank line, or the header
            }
            String[] field = row.split(",", -1);
            if (field.length != 3) {
                throw bad(lineNo, "expected reference,amount,status");
            }

            UUID reference;
            try {
                reference = UUID.fromString(field[0].strip());
            } catch (IllegalArgumentException e) {
                throw bad(lineNo, "\"" + field[0].strip() + "\" is not a transfer id");
            }

            long kobo;
            try {
                // "1500.00" → 150000. "1500.005" has half a kobo in it, so longValueExact() refuses it.
                kobo = new BigDecimal(field[1].strip()).movePointRight(2).longValueExact();
            } catch (NumberFormatException | ArithmeticException e) {
                throw bad(lineNo, "amount \"" + field[1].strip() + "\" is not naira and kobo");
            }
            if (kobo <= 0) {
                throw bad(lineNo, "amount must be more than zero");
            }

            String status = field[2].strip();
            if (!status.equals("SUCCESSFUL") && !status.equals("FAILED")) {
                throw bad(lineNo, "status must be SUCCESSFUL or FAILED");
            }
            lines.add(new Line(lineNo, reference, kobo, status));
        }
        if (lines.isEmpty()) {
            throw new ApiException(400, "empty_report", "The report has no lines");
        }
        return lines;
    }

    private static ApiException bad(int lineNo, String why) {
        return new ApiException(400, "bad_report", "Line " + lineNo + ": " + why + ". Nothing was saved.");
    }
}
