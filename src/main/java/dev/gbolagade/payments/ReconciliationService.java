package dev.gbolagade.payments;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;

/**
 * End-of-day reconciliation: do our records and the bank's agree, to the kobo?
 *
 * Every night the bank sends a settlement report: every payout it received that day and
 * what happened to it. In ONE database transaction we:
 *
 *   1. Save the report. The same file twice is a no-op (its SHA-256 is unique): the Day 3 trick again.
 *   2. Lock the payouts we're about to check, in id order, so a late webhook can't change one halfway.
 *   3. Line both sides up with one FULL OUTER JOIN. A line with no partner, or with a different
 *      amount or status, is a break.
 *   4. Fix only what is safe: a payout still PROCESSING (its webhook never came) takes the bank's
 *      answer through PayoutSettlement, the same path the webhooks use, so a refund happens once.
 *      Everything else goes to a person, with the reason. We never move money on a guess.
 *
 * If anything fails, the whole run rolls back, and the report can simply be uploaded again.
 */
@Service
public class ReconciliationService {

    /** A business day starts at midnight in Lagos, which is 23:00 UTC the day before. */
    static final ZoneId LAGOS = ZoneId.of("Africa/Lagos");

    private static final String AUTO_FIXED = "AUTO_FIXED";
    private static final String NEEDS_REVIEW = "NEEDS_REVIEW";

    private final JdbcTemplate jdbc;
    private final PayoutSettlement settlement;

    public ReconciliationService(JdbcTemplate jdbc, PayoutSettlement settlement) {
        this.jdbc = jdbc;
        this.settlement = settlement;
    }

    public record Result(Map<String, Object> report, boolean replayed) {}

    /** One payout as we see it and as the bank sees it. Either side can be missing (null). */
    private record Pair(UUID transferId, String sender, Long ourAmount, String ourStatus,
                        Long bankAmount, String bankStatus, int copies) {}

    private record Break(Pair pair, String type, String action, String note) {}

    @Transactional
    public Result reconcile(LocalDate businessDate, String csv) {
        List<SettlementFile.Line> lines = SettlementFile.parse(csv);
        String sha = sha256(csv);

        // 1. Claim the report. A second upload of the same file waits here, then gets the first one's result.
        Long reportId = jdbc.query(
                "INSERT INTO settlement_reports (business_date, file_sha256, line_count) VALUES (?, ?, ?) "
                        + "ON CONFLICT (file_sha256) DO NOTHING RETURNING id",
                rs -> rs.next() ? rs.getLong(1) : null, businessDate, sha, lines.size());
        if (reportId == null) {
            Long existing = jdbc.queryForObject("SELECT id FROM settlement_reports WHERE file_sha256 = ?", Long.class, sha);
            return new Result(report(existing), true);
        }
        jdbc.batchUpdate("INSERT INTO settlement_lines (report_id, line_no, reference, amount, status) VALUES (?, ?, ?, ?, ?)",
                lines, 1000, (ps, line) -> {
                    ps.setLong(1, reportId);
                    ps.setInt(2, line.lineNo());
                    ps.setObject(3, line.reference());
                    ps.setLong(4, line.amount());
                    ps.setString(5, line.status());
                });

        // 2. Our side: payouts made that day, plus any payout the bank lists (it may be from yesterday).
        OffsetDateTime dayStart = businessDate.atStartOfDay(LAGOS).toOffsetDateTime();
        OffsetDateTime dayEnd = businessDate.plusDays(1).atStartOfDay(LAGOS).toOffsetDateTime();
        String ours = "bank_account IS NOT NULL AND ((created_at >= ? AND created_at < ?) "
                + "OR id IN (SELECT reference FROM settlement_lines WHERE report_id = ?))";
        jdbc.queryForList("SELECT id FROM transfers WHERE " + ours + " ORDER BY id FOR UPDATE", dayStart, dayEnd, reportId);

        // 3. Both sides, lined up. FULL OUTER JOIN keeps the rows that have no partner: those are the dangerous ones.
        List<Pair> pairs = jdbc.query("""
                WITH bank AS (
                    SELECT DISTINCT ON (reference) reference, amount, status,
                           count(*) OVER (PARTITION BY reference) AS copies
                    FROM settlement_lines WHERE report_id = ?
                    ORDER BY reference, line_no
                ), ours AS (
                    SELECT id, from_account, amount, status FROM transfers WHERE %s
                )
                SELECT coalesce(o.id, b.reference) AS transfer_id, o.from_account,
                       o.amount AS our_amount, o.status AS our_status,
                       b.amount AS bank_amount, b.status AS bank_status, coalesce(b.copies, 0) AS copies
                FROM ours o
                FULL OUTER JOIN bank b ON b.reference = o.id
                ORDER BY 1
                """.formatted(ours),
                (rs, i) -> new Pair(rs.getObject("transfer_id", UUID.class), rs.getString("from_account"),
                        (Long) rs.getObject("our_amount"), rs.getString("our_status"),
                        (Long) rs.getObject("bank_amount"), rs.getString("bank_status"), rs.getInt("copies")),
                reportId, dayStart, dayEnd, reportId);

        int matched = 0;
        List<Break> breaks = new ArrayList<>();
        for (Pair p : pairs) {
            Break b = classify(p);
            if (b == null) {
                matched++;
            } else {
                breaks.add(b);
            }
        }

        // 4. Refunds lock the sender and bank_settlement. Take all those locks first, in id order,
        //    so this run can't deadlock with a payout or a webhook that locks the same accounts.
        TreeSet<String> accounts = new TreeSet<>();
        for (Break b : breaks) {
            if (b.action().equals(AUTO_FIXED) && b.pair().bankStatus().equals("FAILED")) {
                accounts.add(b.pair().sender());
                accounts.add(PayoutService.SETTLEMENT);
            }
        }
        for (String account : accounts) {
            jdbc.queryForList("SELECT id FROM accounts WHERE id = ? FOR UPDATE", account);
        }

        int autoFixed = 0;
        for (Break b : breaks) {
            Pair p = b.pair();
            if (b.action().equals(AUTO_FIXED)) {
                settlement.settle(p.transferId(), TransferStatus.valueOf(p.bankStatus()),
                        "reconciliation: report " + reportId + " says " + p.bankStatus());
                autoFixed++;
            }
            jdbc.update("INSERT INTO reconciliation_breaks (report_id, transfer_id, type, action, our_amount, bank_amount, our_status, bank_status, note) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    reportId, p.transferId(), b.type(), b.action(), p.ourAmount(), p.bankAmount(), p.ourStatus(), p.bankStatus(), b.note());
        }

        // The totals, after the fixes. Any difference left is explained by a break a person can see.
        long bankTotal = jdbc.queryForObject(
                "SELECT coalesce(sum(amount), 0) FROM settlement_lines WHERE report_id = ? AND status = 'SUCCESSFUL'",
                Long.class, reportId);
        long ourTotal = jdbc.queryForObject(
                "SELECT coalesce(sum(amount), 0) FROM transfers WHERE status = 'SUCCESSFUL' AND " + ours,
                Long.class, dayStart, dayEnd, reportId);
        jdbc.update("UPDATE settlement_reports SET matched = ?, auto_fixed = ?, needs_review = ?, bank_total = ?, our_total = ? WHERE id = ?",
                matched, autoFixed, breaks.size() - autoFixed, bankTotal, ourTotal, reportId);

        return new Result(report(reportId), false);
    }

    /** What one difference means, and whether it's safe to fix without a person. null means it matches. */
    private Break classify(Pair p) {
        if (p.copies() > 1) {
            return review(p, "DUPLICATE_LINE", "The bank listed this payout " + p.copies()
                    + " times. Nothing was changed: a person should check which line is right.");
        }
        if (p.ourStatus() == null) {
            return review(p, "UNKNOWN_TO_US", "The bank says it handled " + naira(p.bankAmount())
                    + " for a payout we have no record of.");
        }
        if (p.bankStatus() == null) {
            return review(p, "MISSING_AT_BANK", "We sent " + naira(p.ourAmount()) + ", but the bank's report doesn't list it.");
        }
        if (!p.ourAmount().equals(p.bankAmount())) {
            return review(p, "AMOUNT_MISMATCH", "We sent " + naira(p.ourAmount()) + ", but the bank says " + naira(p.bankAmount()) + ".");
        }
        if (p.ourStatus().equals("PROCESSING")) {
            // The only safe fix: we were waiting for exactly this answer, and the amounts agree.
            String note = p.bankStatus().equals("FAILED")
                    ? "The bank's answer never reached us. Its report says FAILED, so " + p.sender() + " got " + naira(p.ourAmount()) + " back."
                    : "The bank's answer never reached us. Its report says SUCCESSFUL, so the payout is now complete.";
            return new Break(p, "STUCK_PROCESSING", AUTO_FIXED, note);
        }
        if (!p.ourStatus().equals(p.bankStatus())) {
            String note;
            if (p.ourStatus().equals("SUCCESSFUL") && p.bankStatus().equals("FAILED")) {
                note = "We marked this SUCCESSFUL, but the bank says it FAILED. The money never left, so "
                        + p.sender() + " is owed " + naira(p.ourAmount()) + ".";
            } else if (p.ourStatus().equals("FAILED") && p.bankStatus().equals("SUCCESSFUL")) {
                note = "We refunded " + p.sender() + ", but the bank says it paid the " + naira(p.ourAmount())
                        + " out. We are " + naira(p.ourAmount()) + " short.";
            } else {
                note = "We say " + p.ourStatus() + ", the bank says " + p.bankStatus() + ".";
            }
            return review(p, "STATUS_MISMATCH", note);
        }
        return null;
    }

    private static Break review(Pair p, String type, String note) {
        return new Break(p, type, NEEDS_REVIEW, note);
    }

    /** A past run: the totals, and every break with what was done about it. */
    @Transactional(readOnly = true)
    public Map<String, Object> report(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, business_date::text AS business_date, line_count, matched, auto_fixed, needs_review, bank_total, our_total "
                        + "FROM settlement_reports WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new ApiException(404, "report_not_found", "No reconciliation report with id " + id);
        }
        Map<String, Object> r = rows.get(0);
        long bankTotal = ((Number) r.get("bank_total")).longValue();
        long ourTotal = ((Number) r.get("our_total")).longValue();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", r.get("id"));
        body.put("businessDate", r.get("business_date"));
        body.put("lines", r.get("line_count"));
        body.put("matched", r.get("matched"));
        body.put("autoFixed", r.get("auto_fixed"));
        body.put("needsReview", r.get("needs_review"));
        body.put("bankTotal", bankTotal);
        body.put("ourTotal", ourTotal);
        body.put("difference", bankTotal - ourTotal);
        body.put("breaks", jdbc.queryForList(
                "SELECT type, action, transfer_id AS \"transferId\", our_amount AS \"ourAmount\", bank_amount AS \"bankAmount\", "
                        + "our_status AS \"ourStatus\", bank_status AS \"bankStatus\", note "
                        + "FROM reconciliation_breaks WHERE report_id = ? ORDER BY id", id));
        return body;
    }

    /** 150000 → "₦1,500.00" */
    static String naira(long kobo) {
        return String.format(Locale.US, "₦%,.2f", BigDecimal.valueOf(kobo, 2));
    }

    private static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
