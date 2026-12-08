/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.fineract.organisation.teller.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.core.service.SearchParameters;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepository;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.apache.fineract.portfolio.paymentdetail.domain.PaymentDetail;
import org.apache.fineract.portfolio.paymenttype.domain.PaymentType;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Atomic cashier custody linked to the native transaction. Never posts a second GL or teller movement. */
@Service
@RequiredArgsConstructor
public class LoanCashierMovementService {

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final LoanRepository loans;
    private final TellerManagementReadPlatformService teller;

    public record Session(Long id, Long staffId, String staffName, Long tellerId, String tellerName, Long openedByUserId,
            boolean ownSession) {
    }

    public record PaymentMethod(Long id, String instrument) {
    }

    public record Options(List<Session> sessions, List<PaymentMethod> paymentMethods, Long requiredCashierId) {
    }

    public record Selection(Session session, String instrument, Long confirmedByUserId, Long confirmedByStaffId, BigDecimal availableCash) {
    }

    @Transactional(readOnly = true)
    public Options options(Long loanId) {
        security.authenticatedUser().validateHasReadPermission("LOAN");
        Loan loan = loans.findById(loanId).orElseThrow();
        access(loan);
        List<PaymentMethod> methods = jdbc.query("SELECT id, is_cash_payment, code_name, value FROM m_payment_type ORDER BY id",
                (rs, n) -> new PaymentMethod(rs.getLong("id"),
                        instrument(rs.getBoolean("is_cash_payment"), rs.getString("code_name"), rs.getString("value"))));
        var required = jdbc.queryForList("SELECT cashier_id FROM m_loan_committee_funding WHERE loan_id=? AND reversed=FALSE "
                + "AND cashier_receipt_id IS NOT NULL ORDER BY id DESC LIMIT 1", Long.class, loanId);
        return new Options(sessions(loan.getOfficeId(), false), methods, required.isEmpty() ? null : required.getFirst());
    }

    private void access(Loan loan) {
        if (!loan.getOffice().getHierarchy().startsWith(security.authenticatedUser().getOffice().getHierarchy())) {
            throw rule("office.denied", "Loan outside the confirming user's office scope");
        }
    }

    private List<Session> sessions(Long officeId, boolean lock) {
        AppUser actor = security.authenticatedUser();
        var date = DateUtils.getBusinessLocalDate();
        var time = DateUtils.getOffsetDateTimeOfTenant().toLocalTime();
        return jdbc.query("""
                SELECT c.id, c.staff_id, s.display_name, c.teller_id, t.name, c.opened_by_user_id
                FROM m_cashiers c JOIN m_tellers t ON t.id=c.teller_id JOIN m_staff s ON s.id=c.staff_id
                WHERE t.office_id=? AND t.state=300 AND c.closing_balance IS NULL AND c.end_date IS NULL
                AND c.start_date<=? AND (t.valid_from IS NULL OR t.valid_from<=?)
                AND (t.valid_to IS NULL OR t.valid_to>=?)
                AND (c.full_day=TRUE OR (c.start_time IS NOT NULL AND CAST(c.start_time AS time)<=?
                  AND (c.end_time IS NULL OR CAST(c.end_time AS time)>=?)))
                ORDER BY c.id
                """ + (lock ? " FOR UPDATE OF c" : ""), (rs, n) -> {
            Long owner = (Long) rs.getObject("opened_by_user_id");
            Long staff = rs.getLong("staff_id");
            return new Session(rs.getLong("id"), staff, rs.getString("display_name"), rs.getLong("teller_id"), rs.getString("name"), owner,
                    Objects.equals(staff, actor.getStaffId()) && (owner == null || Objects.equals(owner, actor.getId())));
        }, officeId, date, date, date, time, time);
    }

    /** Must run inside the enclosing native command transaction, before it changes balances. */
    public Selection prepare(Loan loan, PaymentDetail detail, Long requested, LocalDate date, boolean cashOut) {
        access(loan);
        return prepareProduct(loan.getOfficeId(), loan.getCurrencyCode(), detail, requested, date, cashOut);
    }

    public Options productOptions(Long officeId) {
        List<PaymentMethod> methods = jdbc.query("SELECT id,is_cash_payment,code_name,value FROM m_payment_type ORDER BY id",
                (rs, n) -> new PaymentMethod(rs.getLong("id"),
                        instrument(rs.getBoolean("is_cash_payment"), rs.getString("code_name"), rs.getString("value"))));
        return new Options(sessions(officeId, false), methods, null);
    }

    public Session lockProductSession(Long officeId, Long cashierId) {
        return sessions(officeId, true).stream().filter(s -> cashierId.equals(s.id())).findFirst()
                .orElseThrow(() -> rule("session.closed", "The original cashier session must remain open for this correction"));
    }

    public Selection prepareProduct(Long officeId, String currencyCode, PaymentDetail detail, Long requested, LocalDate date,
            boolean cashOut) {
        PaymentType method = detail == null ? null : detail.getPaymentType();
        String medium = method == null ? null
                : instrument(Boolean.TRUE.equals(method.getIsCashPayment()), method.getCodeName(), method.getName());
        if (method == null) throw rule("method.required", "Select a payment method before confirming this transaction");
        if (medium == null) {
            if (requested != null) throw rule("method.invalid", "This payment method does not create a cashier movement");
            return null;
        }
        var availableSessions = sessions(officeId, true);
        Session chosen = select(availableSessions, requested);
        if (chosen != null && !DateUtils.getBusinessLocalDate().equals(date)) {
            throw rule("date.invalid", "Cashier movements require the current business date");
        }
        AppUser actor = security.authenticatedUser();
        BigDecimal available = chosen != null && cashOut && "CASH".equals(medium) ? availableCash(chosen.id(), currencyCode) : null;
        return new Selection(chosen, medium, actor.getId(), actor.getStaffId(), available);
    }

    /** The caller must hold the original cashier's session lock for this payout. */
    public void requireProductCashAvailable(Long cashierId, String currencyCode, BigDecimal amount) {
        if (availableCash(cashierId, currencyCode).compareTo(amount) < 0) {
            throw rule("cash.insufficient", "The original cashier has insufficient physical cash for this reversal");
        }
    }

    BigDecimal availableCash(Long cashierId, String currencyCode) {
        // Opening entries are display-only in the legacy netCash aggregate, but remain spendable physical cash.
        BigDecimal opening = jdbc.queryForObject("SELECT COALESCE(SUM(txn_amount),0) FROM m_cashier_transactions "
                + "WHERE cashier_id=? AND currency_code=? AND txn_type=105", BigDecimal.class, cashierId, currencyCode);
        BigDecimal movements = teller
                .retrieveCashierTransactionsWithSummary(cashierId, false, null, null, currencyCode, SearchParameters.builder().build())
                .getNetCash();
        return movements.add(opening == null ? BigDecimal.ZERO : opening);
    }

    public void requirePayoutSession(Long officeId, Long cashierId) {
        if (select(sessions(officeId, true), cashierId) == null) {
            throw rule("session.required", "The original funded cashier session must still be open");
        }
    }

    static Session select(List<Session> available, Long requested) {
        var own = available.stream().filter(Session::ownSession).toList();
        var eligible = own.isEmpty() ? available : own;
        if (requested != null) {
            return eligible.stream().filter(s -> requested.equals(s.id())).findFirst().orElseThrow(() -> rule("session.invalid",
                    "Select an open cashier session in the loan office; use your own session when available"));
        }
        if (available.isEmpty()) return null;
        if (own.size() == 1) return own.getFirst();
        throw rule("session.required", "Select an open cashier session before confirming this cash or cheque action");
    }

    public void capture(Selection selection, LoanTransaction transaction, BigDecimal amount) {
        transaction.setCashierRoutingEvaluated(true);
        if (selection == null || selection.session() == null) return;
        if (amount == null || amount.signum() < 0) throw rule("amount.invalid", "A valid net cashier amount is required");
        if (selection.availableCash() != null && selection.availableCash().compareTo(amount) < 0) {
            throw rule("cash.insufficient", "The selected cashier session has insufficient available cash");
        }
        transaction.setCashierId(selection.session().id());
        // The loan command flushes the native row before the FK is inserted. Its reversal remains the only reversal
        // owner.
        jdbc.update("""
                INSERT INTO m_loan_cashier_movement(transaction_id,cashier_id,session_staff_id,confirmed_by_user_id,
                    confirmed_by_staff_id,confirmed_by_other_operator,instrument,amount,movement_date)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, transaction.getId(), selection.session().id(), selection.session().staffId(), selection.confirmedByUserId(),
                selection.confirmedByStaffId(), !selection.session().ownSession(), selection.instrument(), amount,
                DateUtils.getBusinessLocalDate());
    }

    public void replay(LoanTransaction original, LoanTransaction replacement) {
        if (original == null || replacement == null || replacement.isReversed() || !original.isCashierRoutingEvaluated()) return;
        replacement.setCashierId(original.getCashierId());
        replacement.setCashierRoutingEvaluated(true);
        jdbc.update("""
                INSERT INTO m_loan_cashier_movement(transaction_id,cashier_id,session_staff_id,confirmed_by_user_id,
                    confirmed_by_staff_id,confirmed_by_other_operator,instrument,amount,movement_date,confirmed_at)
                SELECT ?,cashier_id,session_staff_id,confirmed_by_user_id,confirmed_by_staff_id,
                    confirmed_by_other_operator,instrument,amount,movement_date,confirmed_at
                FROM m_loan_cashier_movement WHERE transaction_id=?
                """, replacement.getId(), original.getId());
    }

    /** Prefer stable configured codes. Legacy un-coded cheque methods use exact supported catalog names. */
    static String instrument(boolean cash, String code, String name) {
        if (cash) return "CASH";
        String key = code == null || code.isBlank() ? name : code;
        return key != null && List.of("CHEQUE", "CHECK", "CHEQUE PAYMENT", "CHECK PAYMENT", "CREDESAL_CHEQUE_AJENO", "CHEQUE AJENO")
                .contains(key.strip().toUpperCase(Locale.ROOT)) ? "CHEQUE" : null;
    }

    private static GeneralPlatformDomainRuleException rule(String code, String message) {
        return new GeneralPlatformDomainRuleException("error.msg.loan.cashier." + code, message);
    }
}
