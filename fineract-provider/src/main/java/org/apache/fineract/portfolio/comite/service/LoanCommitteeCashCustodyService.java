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
package org.apache.fineract.portfolio.comite.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.teller.data.CashierTransactionDataValidator;
import org.apache.fineract.organisation.teller.domain.Cashier;
import org.apache.fineract.organisation.teller.domain.CashierRepository;
import org.apache.fineract.organisation.teller.domain.CashierTransaction;
import org.apache.fineract.organisation.teller.domain.CashierTransactionRepository;
import org.apache.fineract.portfolio.comite.domain.LoanCommitteeFundingOperation;
import org.springframework.stereotype.Service;

/** Physical custody only: comité tx2/tx3 and reversal retain exclusive ownership of GL postings. */
@Service
@RequiredArgsConstructor
public class LoanCommitteeCashCustodyService {

    private static final String ENTITY = "COMITE_FUNDING";
    private final PlatformSecurityContext security;
    private final CashierTransactionDataValidator validator;
    private final CashierRepository cashiers;
    private final org.apache.fineract.organisation.teller.service.LoanCashierMovementService loanCashierMovements;
    private final CashierTransactionRepository transactions;

    public void receive(LoanCommitteeFundingOperation op, LocalDate date) {
        if (!date.equals(DateUtils.getBusinessLocalDate()) || op.getCashierReceiptId() != null) {
            throw rule("receipt.invalid", "Committee cash must be received once on the current business date");
        }
        Cashier cashier = activeCashier(op.getOfficeId());
        CashierTransaction receipt = movement(op, cashier, 101, date, "Committee cash received");
        op.setCashierId(cashier.getId());
        op.setCashierReceiptId(receipt.getId());
    }

    public boolean hasReceipt(LoanCommitteeFundingOperation op) {
        if (op.getCashierId() == null || op.getCashierReceiptId() == null || op.getCashierReturnId() != null) return false;
        return transactions.findById(op.getCashierReceiptId())
                .filter(t -> t.getCashier().getId().equals(op.getCashierId()) && Objects.equals(t.getTxnType(), 101)
                        && ENTITY.equals(t.getEntityType()) && Objects.equals(t.getEntityId(), op.getId())
                        && op.getCurrencyCode().equals(t.getCurrencyCode()) && t.getTxnAmount().compareTo(op.getAmount()) == 0)
                .isPresent();
    }

    /** Payout keeps the receiving session; an authorized loan confirmer can act for its employee. */
    public Long requirePayoutAvailable(LoanCommitteeFundingOperation op) {
        if (!hasReceipt(op)) throw rule("receipt.missing", "Cashier custody receipt is missing or changed; controlled review is required");
        loanCashierMovements.requirePayoutSession(op.getOfficeId(), op.getCashierId());
        return op.getCashierId();
    }

    public Long requireAvailable(LoanCommitteeFundingOperation op) {
        if (!hasReceipt(op)) throw rule("receipt.missing", "Cashier custody receipt is missing or changed; controlled review is required");
        Cashier cashier = activeCashier(op.getOfficeId());
        if (!cashier.getId().equals(op.getCashierId())) {
            throw rule("cashier.mismatch", "Use the cashier session that received these committee funds");
        }
        return cashier.getId();
    }

    public void returnFunds(LoanCommitteeFundingOperation op) {
        Long cashierId = requireAvailable(op);
        Cashier cashier = cashiers.findById(cashierId).orElseThrow();
        validator.validateSettleCashAndCashOutTransactions(cashierId, op.getCurrencyCode(), op.getAmount());
        CashierTransaction returned = movement(op, cashier, 102, DateUtils.getBusinessLocalDate(), "Committee cash returned");
        op.setCashierReturnId(returned.getId());
    }

    private CashierTransaction movement(LoanCommitteeFundingOperation op, Cashier cashier, int type, LocalDate date, String label) {
        BigDecimal amount = op.getAmount();
        if (amount == null || amount.signum() <= 0) throw rule("amount.invalid", "A positive net committee amount is required");
        CashierTransaction txn = CashierTransaction
                .createBalanceTransaction(cashier, type, amount, date, op.getCurrencyCode(),
                        label + "; committee " + op.getSessionId() + "; loan " + op.getLoanId() + "; funding " + op.getId())
                .setEntityType(ENTITY).setEntityId(op.getId());
        return transactions.saveAndFlush(txn);
    }

    private Cashier activeCashier(Long officeId) {
        var staff = security.authenticatedUser().getStaff();
        if (staff == null) throw rule("cashier.required", "An assigned open cashier session is required");
        LocalDate date = DateUtils.getBusinessLocalDate();
        LocalTime time = DateUtils.getOffsetDateTimeOfTenant().toLocalTime();
        var active = cashiers.findByStaffIdForRefinancingUpdate(staff.getId()).stream()
                .filter(c -> c.getTeller().getOffice().getId().equals(officeId) && c.getTeller().getStatus() == 300
                        && c.getClosingBalance() == null && !date.isBefore(c.getStartDate())
                        && (c.getEndDate() == null || !date.isAfter(c.getEndDate()))
                        && (c.getTeller().getStartDate() == null || !date.isBefore(c.getTeller().getStartDate()))
                        && (c.getTeller().getEndDate() == null || !date.isAfter(c.getTeller().getEndDate()))
                        && (Boolean.TRUE.equals(c.getIsFullDay())
                                || c.getStartTime() != null && !time.isBefore(LocalTime.parse(c.getStartTime()))
                                        && (c.getEndTime() == null || !time.isAfter(LocalTime.parse(c.getEndTime())))))
                .toList();
        if (active.size() != 1) throw rule("cashier.required", "Exactly one open cashier session in the committee office is required");
        return active.getFirst();
    }

    private GeneralPlatformDomainRuleException rule(String code, String message) {
        return new GeneralPlatformDomainRuleException("error.msg.loan.committee.custody." + code, message);
    }
}
