package org.apache.fineract.portfolio.savings.history;

import static org.apache.fineract.infrastructure.core.domain.AuditableFieldsConstants.CREATED_BY_DB_FIELD;
import static org.apache.fineract.infrastructure.core.domain.AuditableFieldsConstants.CREATED_DATE_DB_FIELD;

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
import org.apache.fineract.infrastructure.security.datascope.DataScopeService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.apache.fineract.portfolio.savings.SavingsAccountTransactionType;
import org.apache.fineract.portfolio.savings.data.RecurringDepositAccountData;
import org.apache.fineract.portfolio.savings.exception.DepositAccountNotFoundException;
import org.apache.fineract.portfolio.savings.history.SavingsHistoryData.Detail;
import org.apache.fineract.portfolio.savings.history.SavingsHistoryData.Event;
import org.apache.fineract.portfolio.savings.history.SavingsHistoryData.Evidence;
import org.apache.fineract.portfolio.savings.history.SavingsHistoryData.Page;
import org.apache.fineract.portfolio.savings.history.SavingsHistoryData.Source;
import org.apache.fineract.portfolio.savings.service.DepositAccountReadPlatformService;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class RecurringDepositHistoryReadService {

    private final PlatformSecurityContext context;
    private final DepositAccountReadPlatformService accounts;
    private final DataScopeService dataScope;
    private final JdbcTemplate jdbc;

    /**
     * @businessCapability accounts.history role=owner
     */
    public Page list(Long accountId, boolean includeAccruals, String category, String fromDate, String toDate, int offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 100
                || !Set.of("all", "transaction", "lifecycle", "renewal", "schedule", "instruction").contains(category)) {
            throw invalid("Invalid history pagination or category");
        }
        LocalDate from = parseDate(fromDate);
        LocalDate to = parseDate(toDate);
        if (from != null && to != null && from.isAfter(to)) {
            throw invalid("fromDate must not follow toDate");
        }
        RecurringDepositAccountData account = visibleAccount(accountId);
        List<Source> sources = new ArrayList<>();
        List<Event> events = load(account, sources);
        List<Event> filtered = filter(events, includeAccruals, category, from, to);
        int start = Math.min(offset, filtered.size());
        return new Page(accountId, account.getClientId(), account.getCurrency().getCode(), filtered.size(), offset, limit,
                filtered.subList(start, (int) Math.min((long) start + limit, filtered.size())), sources,
                List.of("milestones_only", "changes_not_reconstructed", "maturity_schedule_only", "source_links_only",
                        "schedule_current_state_only", "instruction_transfer_links_not_retained"));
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
                "(transaction|renewal|schedule|instruction):[0-9]+|lifecycle:(submitted|approved|activated|rejected|withdrawn|closed|premature_closed)")) {
            throw invalid("Invalid history event identifier");
        }
        RecurringDepositAccountData account = visibleAccount(accountId);
        List<Source> sources = new ArrayList<>();
        Event event = load(account, sources).stream().filter(e -> e.id().equals(eventId)).findFirst()
                .orElseThrow(() -> invalid("History event was not found in this account"));
        List<Evidence> evidence = new ArrayList<>();
        if (event.transactionId() != null) {
            evidence.add(
                    new Evidence("transaction", event.transactionId().toString(), "available", accountId, account.getClientId(), Map.of()));
            transactionEvidence(account, event, evidence, sources);
        } else if (event.category().equals("schedule")) {
            evidence.add(
                    new Evidence("schedule", event.id().split(":")[1], "available", accountId, account.getClientId(), event.details()));
        } else if (event.category().equals("instruction")) {
            evidence.add(new Evidence("instruction_run", event.id().split(":")[1], "available", accountId, account.getClientId(),
                    event.details()));
            evidence.add(new Evidence("standing_instruction", event.details().get("standing_instruction_id"), "available", accountId,
                    account.getClientId(), Map.of()));
        } else if (event.category().equals("renewal")) {
            Long successor = number(event.details().get("successor_account_id"));
            evidence.add(new Evidence("recurring_deposit_account", successor.toString(), "available", successor, account.getClientId(),
                    Map.of("relationship", "successor")));
            evidence.add(new Evidence("account", accountId.toString(), "available", accountId, account.getClientId(), Map.of()));
        } else {
            evidence.add(new Evidence("account", accountId.toString(), "available", accountId, account.getClientId(), Map.of()));
        }
        optional("renewal_origin", "READ_RECURRINGDEPOSITACCOUNT", sources, () -> {
            var scope = dataScope.forSavings("sa", "c");
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT sa.id,sa.client_id FROM m_savings_account current_account "
                    + "JOIN m_savings_account sa ON sa.id=current_account.reinvestment_source_account_id JOIN m_client c ON c.id=sa.client_id "
                    + "WHERE current_account.id=? AND sa.deposit_type_enum=300 AND sa.client_id=? AND sa.group_id IS NULL "
                    + "AND sa.gsim_id IS NULL AND sa.account_type_enum=1" + scope.sql(),
                    scope.mergeLeading(accountId, account.getClientId()));
            rows.forEach(row -> evidence.add(new Evidence("recurring_deposit_account", row.get("id").toString(), "available",
                    ((Number) row.get("id")).longValue(), account.getClientId(), Map.of("relationship", "predecessor"))));
            return !rows.isEmpty();
        });
        evidence.add(new Evidence("terms", accountId.toString(), "available", accountId, account.getClientId(), currentTerms(account)));
        return new Detail(event, evidence, sources.stream().distinct().toList());

    }

    private RecurringDepositAccountData visibleAccount(Long id) {
        context.authenticatedUser().validateHasReadPermission("RECURRINGDEPOSITACCOUNT");
        // The legacy deposit reader does not apply data scope. Authorize scope before reading its DTO or any events.
        var scope = dataScope.forSavings("sa", "c");
        Integer eligible = jdbc.queryForObject("SELECT COUNT(*) FROM m_savings_account sa JOIN m_client c ON c.id=sa.client_id "
                + "WHERE sa.id=? AND sa.deposit_type_enum=300 AND sa.group_id IS NULL AND sa.gsim_id IS NULL "
                + "AND sa.account_type_enum=1" + scope.sql(), Integer.class, scope.mergeLeading(id));
        if (!Integer.valueOf(1).equals(eligible)) throw new DepositAccountNotFoundException(DepositAccountType.RECURRING_DEPOSIT, id);
        return (RecurringDepositAccountData) accounts.retrieveOne(DepositAccountType.RECURRING_DEPOSIT, id);
    }

    private static Map<String, String> currentTerms(RecurringDepositAccountData account) {
        Map<String, String> terms = new LinkedHashMap<>();
        if (account.getDepositAmount() != null) terms.put("deposit_amount", account.getDepositAmount().toPlainString());
        if (account.getNominalAnnualInterestRate() != null)
            terms.put("annual_rate", account.getNominalAnnualInterestRate().toPlainString());
        if (account.getMaturityDate() != null) terms.put("scheduled_maturity_date", account.getMaturityDate().toString());
        if (account.getDepositPeriod() != null) terms.put("deposit_period", account.getDepositPeriod().toString());
        if (account.getDepositPeriodFrequency() != null) terms.put("period_frequency", account.getDepositPeriodFrequency().getValue());
        if (account.getMandatoryRecommendedDepositAmount() != null)
            terms.put("contribution_amount", account.getMandatoryRecommendedDepositAmount().toPlainString());
        if (account.getExpectedFirstDepositOnDate() != null)
            terms.put("expected_first_deposit", account.getExpectedFirstDepositOnDate().toString());
        return terms;
    }

    private List<Event> load(RecurringDepositAccountData account, List<Source> sources) {
        Long id = account.getId();
        Map<String, Event> events = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbc
                .queryForList("SELECT t.id,t.transaction_type_enum,t.transaction_date,t." + CREATED_DATE_DB_FIELD + " AS recorded_at,"
                        + "t.submitted_on_date,t.amount,t.running_balance_derived,t.is_reversed,t.is_reversal,t.original_transaction_id,"
                        + "t.release_id_of_hold_amount,t.reason_for_block,u.username FROM m_savings_account_transaction t "
                        + "LEFT JOIN m_appuser u ON u.id=t." + CREATED_BY_DB_FIELD + " WHERE t.savings_account_id=?", id)) {
            int typeId = ((Number) row.get("transaction_type_enum")).intValue();
            SavingsAccountTransactionType type = SavingsAccountTransactionType.fromInt(typeId);
            boolean reversed = Boolean.TRUE.equals(row.get("is_reversed"));
            boolean reversal = Boolean.TRUE.equals(row.get("is_reversal"));
            String direction = type.getEntryType() == null ? "none" : type.getEntryType().name().toLowerCase(java.util.Locale.ROOT);
            if (reversal && !"none".equals(direction)) {
                direction = "credit".equals(direction) ? "debit" : "credit";
            }
            if (typeId == 20 || typeId == 21) {
                direction = "availability";
            }
            Map<String, String> details = values(row, "original_transaction_id", "release_id_of_hold_amount", "reason_for_block",
                    "submitted_on_date");
            Long tx = ((Number) row.get("id")).longValue();
            Event event = new Event("transaction:" + tx, "transaction", "transaction." + typeId, date(row.get("transaction_date")),
                    recordedAt(row.get("recorded_at")), text(row.get("username")), money(row.get("amount")),
                    money(row.get("running_balance_derived")), direction, reversed, reversal,
                    typeId == 10 && !reversed && !reversal && new BigDecimal(row.get("amount").toString()).signum() >= 0, tx, null,
                    details);
            events.put(event.id(), event);
        }
        sources.add(new Source("transactions", "available"));
        var timeline = account.getTimeline();
        if (timeline != null) {
            milestone(events, "submitted", timeline.getSubmittedOnDate(), timeline.getSubmittedByUsername());
            milestone(events, "approved", timeline.getApprovedOnDate(), timeline.getApprovedByUsername());
            milestone(events, "activated", timeline.getActivatedOnDate(), timeline.getActivatedByUsername());
            milestone(events, "rejected", timeline.getRejectedOnDate(), timeline.getRejectedByUsername());
            milestone(events, "withdrawn", timeline.getWithdrawnOnDate(), timeline.getWithdrawnByUsername());
            milestone(events, account.getStatus() != null && account.getStatus().isPrematureClosed() ? "premature_closed" : "closed",
                    timeline.getClosedOnDate(), timeline.getClosedByUsername());
        }
        sources.add(new Source("lifecycle", "milestones_only"));
        optional("renewals", "READ_RECURRINGDEPOSITACCOUNT", sources, () -> {
            var scope = dataScope.forSavings("sa", "c");
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT sa.id,sa.client_id,sa.activatedon_date,sa.submittedon_date "
                    + "FROM m_savings_account sa JOIN m_client c ON c.id=sa.client_id WHERE sa.reinvestment_source_account_id=? "
                    + "AND sa.deposit_type_enum=300 AND sa.client_id=? AND sa.group_id IS NULL AND sa.gsim_id IS NULL "
                    + "AND sa.account_type_enum=1" + scope.sql(), scope.mergeLeading(id, account.getClientId()));
            for (Map<String, Object> row : rows) {
                // A submitted replacement alone is not proof of completed rollover.
                if (row.get("activatedon_date") == null) continue;
                String eventId = "renewal:" + row.get("id");
                events.put(eventId, new Event(eventId, "renewal", "renewal.completed", date(row.get("activatedon_date")), null, null, null,
                        null, "none", false, false, false, null, null, Map.of("successor_account_id", text(row.get("id")))));
            }
            return !rows.isEmpty();
        });
        optional("schedule", "READ_RECURRINGDEPOSITACCOUNT", sources, () -> {
            List<Map<String, Object>> rows = jdbc
                    .queryForList("SELECT id,duedate,installment,deposit_amount,deposit_amount_completed_derived,completed_derived,"
                            + "obligations_met_on_date FROM m_mandatory_savings_schedule WHERE savings_account_id=?", id);
            for (Map<String, Object> row : rows) {
                String eventId = "schedule:" + row.get("id");
                Map<String, String> details = values(row, "installment", "deposit_amount_completed_derived", "completed_derived",
                        "obligations_met_on_date");
                if (row.get("deposit_amount") != null) details.put("scheduled_amount", money(row.get("deposit_amount")));
                details.put("date_basis", "current_schedule");
                events.put(eventId, new Event(eventId, "schedule", "schedule.installment", date(row.get("duedate")), null, null, null, null,
                        "none", false, false, false, null, null, details));
            }
            return !rows.isEmpty();
        });
        optional("instructions", "READ_STANDINGINSTRUCTION", sources, () -> {
            // Scope the persisted run through its exact instruction/account-details relationship. Do not guess a
            // generated transfer.
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT h.id,h.standing_instruction_id,h.status,h.execution_time,h.amount FROM m_account_transfer_standing_instructions_history h "
                            + "JOIN m_account_transfer_standing_instructions i ON i.id=h.standing_instruction_id "
                            + "JOIN m_account_transfer_details d ON d.id=i.account_transfer_details_id "
                            + "WHERE d.from_savings_account_id=? OR d.to_savings_account_id=?",
                    id, id);
            for (Map<String, Object> row : rows) {
                String eventId = "instruction:" + row.get("id");
                Object execution = row.get("execution_time");
                String day = execution instanceof java.sql.Timestamp stamp ? stamp.toLocalDateTime().toLocalDate().toString()
                        : execution instanceof java.time.LocalDateTime time ? time.toLocalDate().toString() : date(execution);
                // Attempt amount is metadata, not proof of posted money or a balance effect.
                Map<String, String> details = values(row, "standing_instruction_id", "status");
                details.put("attempted_amount", money(row.get("amount")));
                details.put("date_basis", "instruction_execution");
                events.put(eventId, new Event(eventId, "instruction", "instruction.run", day, text(execution), null, null, null, "none",
                        false, false, false, null, null, details));
            }
            return !rows.isEmpty();
        });
        return new ArrayList<>(events.values());
    }

    private void transactionEvidence(RecurringDepositAccountData account, Event event, List<Evidence> evidence, List<Source> sources) {
        Long tx = event.transactionId();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT id FROM m_savings_account_transaction WHERE savings_account_id=? "
                        + "AND id<>? AND (id=? OR id=? OR original_transaction_id=? OR release_id_of_hold_amount=?)",
                account.getId(), tx, number(event.details().get("original_transaction_id")),
                number(event.details().get("release_id_of_hold_amount")), tx, tx)) {
            evidence.add(new Evidence("transaction", row.get("id").toString(), "available", account.getId(), account.getClientId(),
                    Map.of("relationship", "related_transaction")));
        }
        optional("transfers", "READ_ACCOUNTTRANSFER", sources, () -> {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT id,from_savings_transaction_id,to_savings_transaction_id,"
                    + "from_loan_transaction_id,to_loan_transaction_id FROM m_account_transfer_transaction "
                    + "WHERE from_savings_transaction_id=? OR to_savings_transaction_id=?", tx, tx);
            rows.forEach(row -> evidence.add(
                    new Evidence("transfer", row.get("id").toString(), "available", account.getId(), account.getClientId(), Map.of())));
            for (Map<String, Object> row : rows) {
                for (String key : List.of("from_savings_transaction_id", "to_savings_transaction_id")) {
                    Long counterpart = row.get(key) instanceof Number n ? n.longValue() : null;
                    if (counterpart != null && !counterpart.equals(tx)) counterpartEvidence(counterpart, evidence, sources);
                }
            }
            return !rows.isEmpty();
        });
        optional("journals", "READ_JOURNALENTRY", sources, () -> {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT DISTINCT j.transaction_id,j.ref_num FROM acc_gl_journal_entry j "
                    + "WHERE j.savings_transaction_id=? OR j.id IN (SELECT reversal_id FROM acc_gl_journal_entry "
                    + "WHERE savings_transaction_id=? AND reversal_id IS NOT NULL)", tx, tx);
            rows.forEach(row -> evidence.add(new Evidence("journal", row.get("transaction_id").toString(), "available", account.getId(),
                    account.getClientId(), values(row, "ref_num"))));
            return !rows.isEmpty();
        });
        optional("cashier", "READ_TELLER", sources, () -> {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT m.cashier_id,c.teller_id,m.instrument,m.direction,m.amount,"
                    + "m.movement_date,m.confirmed_at,u.username AS confirmed_by FROM m_savings_cashier_movement m "
                    + "JOIN m_cashiers c ON c.id=m.cashier_id JOIN m_appuser u ON u.id=m.confirmed_by_user_id WHERE m.transaction_id=?",
                    tx);
            rows.forEach(row -> evidence.add(
                    new Evidence("cashier", tx.toString(), "available", account.getId(), account.getClientId(), values(row, "cashier_id",
                            "teller_id", "instrument", "direction", "amount", "movement_date", "confirmed_at", "confirmed_by"))));
            return !rows.isEmpty();
        });
        optional("treasury", "READ_TREASURY", sources, () -> {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT m.id,m.business_date,m.movement_type,m.status,m.bank_reference,"
                    + "m.journal_transaction_id,m.ref_num,b.name AS bank_name,l.bank_account_id,l.direction,l.amount "
                    + "FROM m_treasury_movement_link k JOIN m_treasury_movement m ON m.id=k.movement_id "
                    + "JOIN m_treasury_movement_line l ON l.movement_id=m.id JOIN m_treasury_bank_account b ON b.id=l.bank_account_id "
                    + "WHERE k.link_type='savings_transaction' AND k.entity_id=?", tx);
            rows.forEach(row -> evidence.add(new Evidence("treasury", row.get("id").toString(), "available", account.getId(),
                    account.getClientId(), values(row, "business_date", "movement_type", "status", "bank_reference",
                            "journal_transaction_id", "ref_num", "bank_name", "bank_account_id", "direction", "amount"))));
            return !rows.isEmpty();
        });
        // Exact native charge links; charge due dates are not fabricated history events.
        optional("charges", "READ_SAVINGSACCOUNTCHARGE", sources, () -> {
            List<Map<String, Object>> rows = jdbc
                    .queryForList("SELECT savings_account_charge_id,amount FROM m_savings_account_charge_paid_by "
                            + "WHERE savings_account_transaction_id=?", tx);
            rows.forEach(row -> evidence.add(new Evidence("charge", row.get("savings_account_charge_id").toString(), "available",
                    account.getId(), account.getClientId(), values(row, "amount"))));
            return !rows.isEmpty();
        });
        optional("tax", "READ_RECURRINGDEPOSITACCOUNT", sources, () -> {
            List<Map<String, Object>> tax = jdbc.queryForList(
                    "SELECT tax_component_id,amount FROM m_savings_account_transaction_tax_details " + "WHERE savings_transaction_id=?",
                    tx);
            tax.forEach(row -> evidence.add(new Evidence("tax", row.get("tax_component_id").toString(), "available", account.getId(),
                    account.getClientId(), values(row, "tax_component_id", "amount"))));
            return !tax.isEmpty();
        });
    }

    private void counterpartEvidence(Long transactionId, List<Evidence> evidence, List<Source> sources) {
        var scope = dataScope.forSavings("sa", "c");
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT t.id,sa.id AS account_id,sa.client_id,sa.deposit_type_enum "
                        + "FROM m_savings_account_transaction t JOIN m_savings_account sa ON sa.id=t.savings_account_id "
                        + "JOIN m_client c ON c.id=sa.client_id WHERE t.id=? AND sa.deposit_type_enum IN (100,200,300) "
                        + "AND sa.group_id IS NULL AND sa.gsim_id IS NULL AND sa.account_type_enum=1" + scope.sql(),
                scope.mergeLeading(transactionId));
        if (rows.isEmpty()) {
            sources.add(new Source("counterpart", "restricted"));
            return;
        }
        Map<String, Object> row = rows.get(0);
        int depositType = ((Number) row.get("deposit_type_enum")).intValue();
        String permission = depositType == 200 ? "READ_FIXEDDEPOSITACCOUNT"
                : depositType == 300 ? "READ_RECURRINGDEPOSITACCOUNT" : "READ_SAVINGSACCOUNT";
        if (!context.authenticatedUser().hasAnyPermission(permission, "ALL_FUNCTIONS_READ")) {
            sources.add(new Source("counterpart", "restricted"));
            return;
        }
        String kind = depositType == 200 ? "fixed_deposit_transaction"
                : depositType == 300 ? "recurring_deposit_transaction" : "savings_transaction";
        evidence.add(new Evidence(kind, transactionId.toString(), "available", ((Number) row.get("account_id")).longValue(),
                ((Number) row.get("client_id")).longValue(), Map.of()));
        sources.add(new Source("counterpart", "available"));
    }

    private void optional(String name, String permission, List<Source> sources, Supplier<Boolean> read) {
        if (!context.authenticatedUser().hasAnyPermission(permission, "ALL_FUNCTIONS_READ")) {
            sources.add(new Source(name, "restricted"));
            return;
        }
        try {
            sources.add(new Source(name, read.get() ? "available" : "not_recorded"));
        } catch (DataAccessException ex) {
            // Source failure must never masquerade as no evidence, or expose SQL/server details to the operator.
            sources.add(new Source(name, "unavailable"));
        }
    }

    private static void milestone(Map<String, Event> events, String type, LocalDate date, String actor) {
        if (date != null) {
            String id = "lifecycle:" + type;
            events.put(id, new Event(id, "lifecycle", id.replace(':', '.'), date.toString(), null, actor, null, null, "none", false, false,
                    false, null, null, Map.of()));
        }
    }

    private static LocalDate parseDate(String value) {
        try {
            return value == null || value.isBlank() ? null : LocalDate.parse(value);
        } catch (DateTimeParseException ex) {
            throw invalid("History dates must use yyyy-MM-dd");
        }
    }

    private static Long number(String value) {
        return value == null ? null : Long.valueOf(value);
    }

    private static String recordedAt(Object value) {
        if (value instanceof java.sql.Timestamp timestamp) return timestamp.toInstant().toString();
        if (value instanceof java.time.OffsetDateTime timestamp) return timestamp.toInstant().toString();
        return text(value);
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

    private static Map<String, String> values(Map<String, Object> row, String... keys) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String key : keys) {
            if (row.get(key) != null) {
                result.put(key, text(row.get(key)));
            }
        }
        return result;
    }

    private static GeneralPlatformDomainRuleException invalid(String message) {
        return new GeneralPlatformDomainRuleException("error.msg.recurringdeposit.history.invalid", message);
    }
}
