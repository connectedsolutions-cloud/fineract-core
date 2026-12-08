package org.apache.fineract.portfolio.shareaccounts.history;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.savings.history.SavingsHistoryData.Detail;
import org.apache.fineract.portfolio.savings.history.SavingsHistoryData.Event;
import org.apache.fineract.portfolio.savings.history.SavingsHistoryData.Evidence;
import org.apache.fineract.portfolio.savings.history.SavingsHistoryData.Page;
import org.apache.fineract.portfolio.savings.history.SavingsHistoryData.Source;
import org.apache.fineract.portfolio.shareaccounts.data.ShareAccountData;
import org.apache.fineract.portfolio.shareaccounts.service.ShareAccountReadPlatformService;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Uses the savings wire contract and retained share records; never executes a financial command. */
@Service
@RequiredArgsConstructor
public class ShareHistoryReadService {

    private final PlatformSecurityContext context;
    private final ShareAccountReadPlatformService accounts;
    private final JdbcTemplate jdbc;

    private static final Set<String> CATEGORIES = Set.of("all", "transaction", "lifecycle", "certificate", "payment", "dividend", "yield",
            "correction");
    // Exact native accounting relationship survives payment-pointer clearing. No prefix/date/amount matching.
    private static final String BANK_IDS = "SELECT DISTINCT m0.id FROM m_treasury_movement m0 "
            + "JOIN acc_gl_journal_entry j ON j.transaction_id=m0.journal_transaction_id "
            + "JOIN m_share_account_transactions t ON t.id=j.share_transaction_id "
            + "WHERE t.account_id=? AND m0.movement_type='share_purchase_funding'";

    /**
     * @businessCapability accounts.history role=owner
     */
    public Page list(Long accountId, boolean includeAccruals, String category, String fromDate, String toDate, int offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 100 || !CATEGORIES.contains(category))
            throw invalid("Invalid history pagination or category");
        LocalDate from = parseDate(fromDate);
        LocalDate to = parseDate(toDate);
        if (from != null && to != null && from.isAfter(to)) throw invalid("fromDate must not follow toDate");
        ShareAccountData account = visibleAccount(accountId);
        List<Source> sources = new ArrayList<>();
        List<Event> events = filter(load(accountId, account, sources), includeAccruals, category, from, to);
        int start = Math.min(offset, events.size());
        return new Page(accountId, account.getClientId(), account.getCurrency().getCode(), events.size(), offset, limit,
                events.subList(start, (int) Math.min((long) start + limit, events.size())), sources,
                List.of("milestones_only", "changes_not_reconstructed", "payment_links_may_be_cleared", "certificate_state_only"));
    }

    static List<Event> filter(List<Event> events, boolean includeAccruals, String category, LocalDate from, LocalDate to) {
        return events.stream().filter(e -> includeAccruals || !e.routineAccrual())
                .filter(e -> "all".equals(category) || e.category().equals(category))
                .filter(e -> from == null || e.date().compareTo(from.toString()) >= 0)
                .filter(e -> to == null || e.date().compareTo(to.toString()) <= 0)
                .sorted(Comparator.comparing(Event::date).reversed().thenComparing(Event::id)).toList();
    }

    public Detail detail(Long accountId, String eventId) {
        if (eventId == null || !eventId.matches(
                "(transaction|certificate|printed|cashier|treasury|dividend|settlement|correction):[0-9]+|lifecycle:(submitted|approved|activated|rejected|closed)")) {
            throw invalid("Invalid share history event identifier");
        }
        ShareAccountData account = visibleAccount(accountId);
        List<Source> sources = new ArrayList<>();
        Event event = load(accountId, account, sources).stream().filter(e -> e.id().equals(eventId)).findFirst()
                .orElseThrow(() -> invalid("History event was not found in this account"));
        List<Evidence> evidence = new ArrayList<>();
        evidence.add(new Evidence("account", accountId.toString(), "available", accountId, account.getClientId(), Map.of()));
        if (event.transactionId() != null) {
            evidence.add(new Evidence("share_transaction", event.transactionId().toString(), "available", accountId, account.getClientId(),
                    event.details()));
            shareTransactionEvidence(accountId, account, event.transactionId(), evidence, sources);
        }
        String prefix = event.id().split(":")[0];
        String id = event.id().split(":")[1];
        if (Set.of("certificate", "printed").contains(prefix)) {
            evidence.add(new Evidence("certificate", id, "available", accountId, account.getClientId(), event.details()));
        } else if (Set.of("cashier", "treasury", "dividend", "settlement").contains(prefix)) {
            evidence.add(new Evidence(prefix, id, "available", accountId, account.getClientId(), event.details()));
        }
        String savingsId = event.details().get("savings_transaction_id");
        if (savingsId != null) savingsEvidence(accountId, account, Long.valueOf(savingsId), evidence, sources);
        if (event.details().containsKey("journal_transaction_id")) {
            optional("journals", "READ_JOURNALENTRY", sources, () -> {
                List<Map<String, Object>> rows = jdbc.queryForList(
                        "SELECT DISTINCT transaction_id,ref_num FROM acc_gl_journal_entry WHERE transaction_id=?",
                        event.details().get("journal_transaction_id"));
                addRows("journal", "transaction_id", rows, accountId, account, evidence);
                return !rows.isEmpty();
            });
        }
        return new Detail(event, evidence, sources.stream().distinct().toList());
    }

    private ShareAccountData visibleAccount(Long id) {
        context.authenticatedUser().validateHasReadPermission("SHAREACCOUNTPURCHASE");
        // Existing reader applies client/office data scope before related tables are read.
        return accounts.retrieveOne(id, false);
    }

    private List<Event> load(Long accountId, ShareAccountData account, List<Source> sources) {
        Map<String, Event> events = new LinkedHashMap<>();
        // Deliberately include inactive rows: the ordinary account projection is current-state only.
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT id,transaction_date,type_enum,status_enum,total_shares,unit_price,amount,amount_paid,charge_amount,"
                        + "is_active,payment_detail_id,cashier_transaction_id,redemption_savings_transaction_id FROM m_share_account_transactions WHERE account_id=?",
                accountId)) {
            Long tx = number(row.get("id"));
            int type = row.get("type_enum") instanceof Number n ? n.intValue() : 0;
            boolean routine = false; // Hide only a positively identified routine subledger accrual, not an
                                     // unknown/opening entry.
            Map<String, String> details = values(row, "status_enum", "total_shares", "unit_price", "amount_paid", "charge_amount",
                    "is_active");
            // Linked savings identifiers are consumed only through the independently authorized savings read.
            if (row.get("redemption_savings_transaction_id") != null)
                details.put("savings_transaction_id", text(row.get("redemption_savings_transaction_id")));
            put(events, "transaction:" + tx, type == 800 ? "yield" : "transaction", "transaction." + type, row.get("transaction_date"),
                    null, null, row.get("amount"), "none", false, false, routine, tx, details);
        }
        sources.add(new Source("transactions", "available"));
        var timeline = account.getTimeline();
        if (timeline != null) {
            milestone(events, "submitted", timeline.getSubmittedOnDate(), timeline.getSubmittedByUsername());
            milestone(events, "approved", timeline.getApprovedDate(), timeline.getApprovedByUsername());
            milestone(events, "activated", timeline.getActivatedDate(), timeline.getActivatedByUsername());
            milestone(events, "rejected", timeline.getRejectedDate(), timeline.getRejectedByUsername());
            milestone(events, "closed", timeline.getClosedDate(), timeline.getClosedByUsername());
        }
        sources.add(new Source("lifecycle", "milestones_only"));
        optional("yield", "READ_SHAREACCOUNTPURCHASE", sources, () -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT id,share_transaction_id,accrual_date,entry_type,base_amount,annual_rate,day_count_basis,"
                            + "accrued_amount,booked_amount,source_reference,imported FROM m_share_account_yield_accrual WHERE share_account_id=?",
                    accountId);
            for (Map<String, Object> row : rows) {
                String id = "transaction:" + row.get("share_transaction_id");
                Event original = events.get(id);
                if (original == null) continue;
                Map<String, String> details = new LinkedHashMap<>(original.details());
                details.putAll(values(row, "entry_type", "base_amount", "annual_rate", "day_count_basis", "accrued_amount", "booked_amount",
                        "source_reference", "imported"));
                details.put("accrual_id", text(row.get("id")));
                events.put(id,
                        new Event(original.id(), "yield", "OPENING".equals(row.get("entry_type")) ? "yield.opening" : original.type(),
                                date(row.get("accrual_date")), null, null, money(row.get("booked_amount")), null, "none", false, false,
                                "true".equals(original.details().get("is_active")) && nonNegative(row.get("booked_amount"))
                                        && "ACCRUAL".equals(row.get("entry_type")),
                                original.transactionId(), null, details));
            }
            return !rows.isEmpty();
        });
        optional("settlements", "READ_SHAREACCOUNTPURCHASE", sources, () -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT id,settlement_date,amount,reference,savings_transaction_id FROM m_share_account_yield_settlement WHERE share_account_id=?",
                    accountId);
            rows.forEach(row -> put(events, "settlement:" + row.get("id"), "yield", "yield.settlement", row.get("settlement_date"), null,
                    null, row.get("amount"), "debit", false, false, false, null, values(row, "reference", "savings_transaction_id")));
            return !rows.isEmpty();
        });
        optional("certificates", "READ_SHAREACCOUNT", sources, () -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT id,certificate_date,created_at,printed_at,certificate_number,provisional_number,"
                            + "native_status,source_system,represented_shares,share_serial_start,share_serial_end FROM credesal_share_certificate WHERE share_account_id=?",
                    accountId);
            for (Map<String, Object> row : rows) {
                Map<String, String> details = values(row, "certificate_number", "provisional_number", "native_status", "source_system",
                        "represented_shares", "share_serial_start", "share_serial_end");
                put(events, "certificate:" + row.get("id"), "certificate", "certificate.record", row.get("certificate_date"),
                        row.get("created_at"), null, null, "none", false, false, false, null, details);
                if (row.get("printed_at") != null) put(events, "printed:" + row.get("id"), "certificate", "certificate.printed",
                        datePart(row.get("printed_at")), row.get("printed_at"), null, null, "none", false, false, false, null, details);
            }
            return !rows.isEmpty();
        });
        optional("dividends", "READ_SHAREACCOUNTDIVIDENDS", sources, () -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT d.id,d.amount,d.status,d.savings_transaction_id,d.dividend_pay_out_id,p.dividend_period_start_date,"
                            + "p.dividend_period_end_date,p.created_date AS recorded_at,s.transaction_date FROM m_share_account_dividend_details d "
                            + "JOIN m_share_product_dividend_pay_out p ON p.id=d.dividend_pay_out_id LEFT JOIN m_savings_account_transaction s ON s.id=d.savings_transaction_id WHERE d.account_id=?",
                    accountId);
            for (Map<String, Object> row : rows) {
                Map<String, String> details = values(row, "status", "savings_transaction_id", "dividend_pay_out_id",
                        "dividend_period_start_date", "dividend_period_end_date");
                boolean paid = row.get("savings_transaction_id") != null;
                details.put("date_basis", paid ? "savings_transaction" : "dividend_pool_recorded");
                put(events, "dividend:" + row.get("id"), "dividend", paid ? "dividend.payment" : "dividend.allocation",
                        paid ? row.get("transaction_date") : datePart(row.get("recorded_at")), row.get("recorded_at"), null,
                        row.get("amount"), paid ? "debit" : "none", false, false, false, null, details);
            }
            return !rows.isEmpty();
        });
        optional("cashier", "READ_TELLER", sources, () -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT t.id,t.txn_date,t.txn_type,t.txn_amount,t.created_date,t.cashier_id,c.teller_id FROM m_cashier_transactions t "
                            + "JOIN m_cashiers c ON c.id=t.cashier_id WHERE t.entity_type='share account' AND t.entity_id=?",
                    accountId);
            for (Map<String, Object> row : rows) {
                boolean returned = Integer.valueOf(104).equals(((Number) row.get("txn_type")).intValue());
                put(events, "cashier:" + row.get("id"), "payment", returned ? "payment.return" : "payment.collection", row.get("txn_date"),
                        row.get("created_date"), null, row.get("txn_amount"), returned ? "debit" : "credit", false, returned, false, null,
                        values(row, "cashier_id", "teller_id", "txn_type"));
            }
            return !rows.isEmpty();
        });
        optional("treasury", "READ_TREASURY", sources, () -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT m.id,m.business_date,m.created_on,m.amount,m.status,m.journal_transaction_id,m.ref_num,m.bank_reference,m.reverses_movement_id "
                            + "FROM m_treasury_movement m WHERE m.id IN (" + BANK_IDS + ") OR m.reverses_movement_id IN (" + BANK_IDS + ")",
                    accountId, accountId);
            for (Map<String, Object> row : rows) {
                boolean reversal = row.get("reverses_movement_id") != null;
                put(events, "treasury:" + row.get("id"), "payment", reversal ? "payment.bank_return" : "payment.bank",
                        row.get("business_date"), row.get("created_on"), null, row.get("amount"), reversal ? "debit" : "credit",
                        "REVERSED".equals(row.get("status")), reversal, false, null,
                        values(row, "status", "journal_transaction_id", "ref_num", "bank_reference", "reverses_movement_id"));
            }
            return !rows.isEmpty();
        });
        optional("corrections", "READ_JOURNALENTRY", sources, () -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT MIN(c.id) AS id,c.transaction_id,c.transaction_date,c.ref_num,j.share_transaction_id "
                            + "FROM acc_gl_journal_entry j JOIN acc_gl_journal_entry c ON c.id=j.reversal_id JOIN m_share_account_transactions t ON t.id=j.share_transaction_id "
                            + "WHERE t.account_id=? GROUP BY c.transaction_id,c.transaction_date,c.ref_num,j.share_transaction_id",
                    accountId);
            rows.forEach(row -> {
                Map<String, String> details = values(row, "ref_num");
                details.put("journal_transaction_id", text(row.get("transaction_id")));
                put(events, "correction:" + row.get("id"), "correction", "correction.journal", row.get("transaction_date"), null, null,
                        null, "none", false, true, false, number(row.get("share_transaction_id")), details);
            });
            return !rows.isEmpty();
        });
        return new ArrayList<>(events.values());
    }

    private void shareTransactionEvidence(Long accountId, ShareAccountData account, Long tx, List<Evidence> evidence,
            List<Source> sources) {
        optional("journals", "READ_JOURNALENTRY", sources, () -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT DISTINCT transaction_id,ref_num FROM acc_gl_journal_entry WHERE share_transaction_id=? "
                            + "OR id IN (SELECT reversal_id FROM acc_gl_journal_entry WHERE share_transaction_id=? AND reversal_id IS NOT NULL)",
                    tx, tx);
            addRows("journal", "transaction_id", rows, accountId, account, evidence);
            return !rows.isEmpty();
        });
        optional("payment", "READ_SHAREACCOUNTPURCHASE", sources, () -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT p.id,pt.value AS payment_method,p.check_number,p.receipt_number,p.bank_number FROM m_share_account_transactions t "
                            + "JOIN m_payment_detail p ON p.id=t.payment_detail_id LEFT JOIN m_payment_type pt ON pt.id=p.payment_type_id WHERE t.account_id=? AND t.id=?",
                    accountId, tx);
            addRows("payment", "id", rows, accountId, account, evidence);
            return !rows.isEmpty();
        });
        optional("cashier", "READ_TELLER", sources, () -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT c.id,c.txn_date,c.txn_amount,c.txn_type,c.cashier_id,s.teller_id FROM m_share_account_transactions t "
                            + "JOIN m_cashier_transactions c ON c.id=t.cashier_transaction_id JOIN m_cashiers s ON s.id=c.cashier_id WHERE t.account_id=? AND t.id=?",
                    accountId, tx);
            addRows("cashier", "id", rows, accountId, account, evidence);
            return !rows.isEmpty();
        });
        optional("charges", "READ_SHAREACCOUNTCHARGE", sources, () -> {
            List<Map<String, Object>> rows = jdbc
                    .queryForList("SELECT p.charge_transaction_id AS id,p.amount,c.is_active FROM m_share_account_charge_paid_by p "
                            + "JOIN m_share_account_charge c ON c.id=p.charge_transaction_id WHERE p.share_transaction_id=?", tx);
            addRows("charge", "id", rows, accountId, account, evidence);
            return !rows.isEmpty();
        });
        // Exact payment ID or persisted journal relationship; no same-day/amount guessing after undo clears pointers.
        optional("treasury", "READ_TREASURY", sources, () -> {
            String nativeBankIds = "SELECT m0.id FROM m_treasury_movement m0 JOIN acc_gl_journal_entry j "
                    + "ON j.transaction_id=m0.journal_transaction_id WHERE j.share_transaction_id=? AND m0.movement_type='share_purchase_funding'";
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT DISTINCT m.id,m.business_date,m.amount,m.status,m.ref_num,m.journal_transaction_id,m.bank_reference FROM m_treasury_movement m "
                            + "WHERE m.id IN (SELECT k.movement_id FROM m_treasury_movement_link k JOIN m_share_account_transactions t "
                            + "ON k.link_type='share_payment' AND k.entity_id=t.payment_detail_id WHERE t.account_id=? AND t.id=?) "
                            + "OR m.id IN (" + nativeBankIds + ") OR m.reverses_movement_id IN (" + nativeBankIds + ")",
                    accountId, tx, tx, tx);
            addRows("treasury", "id", rows, accountId, account, evidence);
            return !rows.isEmpty();
        });
    }

    private void savingsEvidence(Long accountId, ShareAccountData account, Long tx, List<Evidence> evidence, List<Source> sources) {
        optional("savings", "READ_SAVINGSACCOUNT", sources, () -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT t.id,t.savings_account_id,t.amount,t.transaction_date,t.is_reversed,t.original_transaction_id "
                            + "FROM m_savings_account_transaction t JOIN m_savings_account s ON s.id=t.savings_account_id "
                            + "WHERE t.id=? AND s.client_id=? AND s.group_id IS NULL AND s.gsim_id IS NULL AND s.deposit_type_enum=100",
                    tx, account.getClientId());
            for (Map<String, Object> row : rows) {
                Long savingsId = number(row.get("savings_account_id"));
                evidence.add(new Evidence("savings_transaction", text(row.get("id")), "available", savingsId, account.getClientId(),
                        values(row, "amount", "transaction_date", "is_reversed", "original_transaction_id")));
            }
            if (!rows.isEmpty()) optional("journals", "READ_JOURNALENTRY", sources, () -> {
                List<Map<String, Object>> journals = jdbc.queryForList(
                        "SELECT DISTINCT transaction_id,ref_num FROM acc_gl_journal_entry WHERE savings_transaction_id=? "
                                + "OR id IN (SELECT reversal_id FROM acc_gl_journal_entry WHERE savings_transaction_id=? AND reversal_id IS NOT NULL)",
                        tx, tx);
                addRows("journal", "transaction_id", journals, accountId, account, evidence);
                return !journals.isEmpty();
            });
            return !rows.isEmpty();
        });
    }

    private void addRows(String kind, String key, List<Map<String, Object>> rows, Long accountId, ShareAccountData account,
            List<Evidence> evidence) {
        for (Map<String, Object> row : rows) {
            Map<String, String> details = values(row, row.keySet().stream().filter(k -> !k.equalsIgnoreCase(key))
                    .map(k -> k.toLowerCase(java.util.Locale.ROOT)).toArray(String[]::new));
            String id = text(row.get(key));
            if (evidence.stream().noneMatch(e -> e.kind().equals(kind) && e.id().equals(id)))
                evidence.add(new Evidence(kind, id, "available", accountId, account.getClientId(), details));
        }
    }

    private void optional(String name, String permission, List<Source> sources, Supplier<Boolean> read) {
        if (!context.authenticatedUser().hasAnyPermission(permission, "ALL_FUNCTIONS_READ")) {
            sources.add(new Source(name, "restricted"));
            return;
        }
        try {
            sources.add(new Source(name, read.get() ? "available" : "not_recorded"));
        } catch (DataAccessException ex) {
            sources.add(new Source(name, "unavailable"));
        }
    }

    private static void put(Map<String, Event> events, String id, String category, String type, Object effectiveDate, Object recorded,
            String actor, Object amount, String direction, boolean reversed, boolean reversal, boolean routine, Long transactionId,
            Map<String, String> details) {
        if (effectiveDate == null) return; // Missing dates are a coverage limit, never invented from the current
                                           // business date.
        events.put(id, new Event(id, category, type, date(effectiveDate), timestamp(recorded), actor, money(amount), null, direction,
                reversed, reversal, routine, transactionId, null, details));
    }

    private static void milestone(Map<String, Event> events, String type, LocalDate date, String actor) {
        if (date != null) put(events, "lifecycle:" + type, "lifecycle", "lifecycle." + type, date, null, actor, null, "none", false, false,
                false, null, Map.of());
    }

    private static boolean nonNegative(Object value) {
        return value != null && new BigDecimal(value.toString()).signum() >= 0;
    }

    private static Long number(Object value) {
        return value == null ? null : ((Number) value).longValue();
    }

    private static String text(Object value) {
        return value == null ? null : value.toString();
    }

    private static String money(Object value) {
        return value == null ? null : new BigDecimal(value.toString()).toPlainString();
    }

    private static String date(Object value) {
        return value instanceof java.sql.Date d ? d.toLocalDate().toString() : text(value);
    }

    private static String datePart(Object value) {
        return value == null ? null : value.toString().substring(0, 10);
    }

    private static String timestamp(Object value) {
        if (value instanceof java.time.OffsetDateTime d) return d.toInstant().toString();
        return text(value); // Local non-audited timestamps have no invented timezone.
    }

    private static Map<String, String> values(Map<String, Object> row, String... keys) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String key : keys)
            if (row.get(key) != null) result.put(key, text(row.get(key)));
        return result;
    }

    private static LocalDate parseDate(String value) {
        try {
            return value == null || value.isBlank() ? null : LocalDate.parse(value);
        } catch (DateTimeParseException ex) {
            throw invalid("History dates must use yyyy-MM-dd");
        }
    }

    private static GeneralPlatformDomainRuleException invalid(String message) {
        return new GeneralPlatformDomainRuleException("error.msg.share.history.invalid", message);
    }
}
