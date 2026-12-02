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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.portfolio.loanaccount.exception.InvalidLoanStateTransitionException;
import org.junit.jupiter.api.Test;

class ComiteApplyFailuresTest {

    @Test
    void disbursementBeforeApprovalNamesTheLoanAndBothDates() {
        ApiParameterError error = ComiteApplyFailures.disbursementBeforeApproval("000000528", 528L, LocalDate.of(2026, 12, 1),
                LocalDate.of(2026, 12, 2));

        assertEquals(ComiteApplyFailures.DISBURSEMENT_BEFORE_APPROVAL, error.getUserMessageGlobalisationCode());
        assertTrue(error.getDefaultUserMessage().contains("Loan 000000528"));
        assertTrue(error.getDefaultUserMessage().contains("2026-12-01"));
        assertTrue(error.getDefaultUserMessage().contains("2026-12-02"));
        assertTrue(error.getDefaultUserMessage().contains("Change the expected disbursement date to 2026-12-02"));
        assertEquals("000000528", error.getArgs().get(0).getValue());
        assertEquals("2026-12-01", error.getArgs().get(1).getValue());
        assertEquals("2026-12-02", error.getArgs().get(2).getValue());
    }

    @Test
    void failedApplyKeepsEveryLoanAndSaysNothingWasSaved() {
        ApiParameterError first = ComiteApplyFailures.disbursementBeforeApproval("000000528", 528L, LocalDate.of(2026, 12, 1),
                LocalDate.of(2026, 12, 2));
        ApiParameterError second = ComiteApplyFailures.disbursementBeforeApproval("000000527", 527L, LocalDate.of(2026, 12, 1),
                LocalDate.of(2026, 12, 2));

        PlatformApiDataValidationException failure = ComiteApplyFailures.failed(List.of(first, second));

        assertEquals(3, failure.getErrors().size());
        assertEquals(ComiteApplyFailures.NOTHING_SAVED, failure.getErrors().get(2).getUserMessageGlobalisationCode());
        assertTrue(failure.getDefaultUserMessage().contains("000000528"));
        assertTrue(failure.getDefaultUserMessage().contains("000000527"));
        assertTrue(failure.getDefaultUserMessage().contains(ComiteApplyFailures.NOTHING_SAVED_MESSAGE));
    }

    @Test
    void loanFailureUsesThePlatformMessageAndFallsBackToTheLoanId() {
        InvalidLoanStateTransitionException cause = new InvalidLoanStateTransitionException("approval", "not.allowed",
                "Loan Account Approval is not allowed. Loan Account is not in submitted and pending approval state.");

        ApiParameterError error = ComiteApplyFailures.loanFailed(null, 527L, cause);

        assertEquals(ComiteApplyFailures.LOAN_FAILED, error.getUserMessageGlobalisationCode());
        assertTrue(error.getDefaultUserMessage().startsWith("Loan #527 was not approved."));
        assertTrue(error.getDefaultUserMessage().contains("not in submitted and pending approval state"));
    }

    @Test
    void knownApprovalFailuresExplainWhatStaffShouldDo() {
        ApiParameterError alreadyApproved = ComiteApplyFailures.alreadyApproved("000000528", 528L);
        assertEquals(ComiteApplyFailures.ALREADY_APPROVED, alreadyApproved.getUserMessageGlobalisationCode());
        assertTrue(alreadyApproved.getDefaultUserMessage().contains("already approved"));
        assertTrue(alreadyApproved.getDefaultUserMessage().contains("Remove it from this session"));

        ApiParameterError active = ComiteApplyFailures.notWaitingForApproval("000000527", 527L,
                org.apache.fineract.portfolio.loanaccount.domain.LoanStatus.ACTIVE);
        assertEquals(ComiteApplyFailures.NOT_WAITING, active.getUserMessageGlobalisationCode());
        assertTrue(active.getDefaultUserMessage().contains("because it is active"));
        assertEquals("loanStatusType.active", active.getArgs().get(1).getValue());

        InvalidLoanStateTransitionException amount = new InvalidLoanStateTransitionException("approval",
                "amount.can't.be.greater.than.loan.amount.demanded",
                "Loan approved amount can't be greater than loan amount demanded.", new java.math.BigDecimal("100.00"),
                new java.math.BigDecimal("150.00"));
        ApiParameterError aboveRequested = ComiteApplyFailures.fromApprovalFailure("000000528", 528L, LocalDate.of(2026, 12, 2), amount);
        assertEquals(ComiteApplyFailures.AMOUNT_ABOVE_REQUESTED, aboveRequested.getUserMessageGlobalisationCode());
        assertTrue(aboveRequested.getDefaultUserMessage().contains("150.00"));
        assertTrue(aboveRequested.getDefaultUserMessage().contains("100.00"));

        org.apache.fineract.accounting.cutoff.AccountingCutoffViolationException cutoff = new org.apache.fineract.accounting.cutoff.AccountingCutoffViolationException(
                "closed", LocalDate.of(2026, 12, 2));
        ApiParameterError closedAccounting = ComiteApplyFailures.processingFailed("000000528", 528L, cutoff);
        assertEquals(ComiteApplyFailures.ACCOUNTING_CUTOFF, closedAccounting.getUserMessageGlobalisationCode());
        assertTrue(closedAccounting.getDefaultUserMessage().contains("accounting is closed for 2026-12-02"));
        assertTrue(closedAccounting.getDefaultUserMessage().contains("cashier charges"));
    }
}
