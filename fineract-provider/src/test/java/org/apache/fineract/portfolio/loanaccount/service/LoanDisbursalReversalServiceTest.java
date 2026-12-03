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
package org.apache.fineract.portfolio.loanaccount.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.apache.fineract.accounting.cutoff.AccountingCutoffPolicyService;
import org.apache.fineract.accounting.journalentry.domain.JournalEntryRepository;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.account.domain.AccountTransferRepository;
import org.apache.fineract.portfolio.comite.service.LoanCommitteeFundingService;
import org.apache.fineract.portfolio.loanaccount.domain.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

class LoanDisbursalReversalServiceTest {

    @Mock
    jakarta.persistence.EntityManager entityManager;
    @Mock
    LoanRecoveryReceiptService recoveryReceipts;
    @Mock
    LoanRepository loans;
    @Mock
    JournalEntryRepository journals;
    @Mock
    LoanCommitteeFundingService committee;
    @Mock
    AccountTransferRepository transfers;
    @Mock
    LoanRefinancingOperationRepository refinancing;
    @Mock(answer = Answers.RETURNS_DEEP_STUBS)
    PlatformSecurityContext security;
    @Mock
    AccountingCutoffPolicyService cutoff;
    @Mock
    AccountingProcessorHelper helper;
    @Mock(answer = Answers.RETURNS_DEEP_STUBS)
    Loan loan;
    @InjectMocks
    LoanDisbursalReversalService service;
    AutoCloseable mocks;
    LocalDate business = LocalDate.of(2026, 12, 1);

    @BeforeEach
    void setup() {
        mocks = MockitoAnnotations.openMocks(this);
        when(recoveryReceipts.plan(any(), any(), any(), any())).thenReturn(LoanRecoveryReceiptService.RecoveryPlan.empty());
        ThreadLocalContextUtil.setBusinessDates(new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, business)));
        when(loans.findById(1L)).thenReturn(Optional.of(loan));
        when(loan.getId()).thenReturn(1L);
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        when(loan.getOffice().getHierarchy()).thenReturn(".1.");
        when(security.authenticatedUser().getOffice().getHierarchy()).thenReturn(".1.");
        when(committee.preservedTransactionIds(1L)).thenReturn(Set.of());
        when(transfers.findAllByLoanId(1L)).thenReturn(List.of());
    }

    @AfterEach
    void close() throws Exception {
        ThreadLocalContextUtil.reset();
        mocks.close();
    }

    private LoanTransaction transaction(Long id, LoanTransactionType type, LocalDate date) {
        LoanTransaction t = mock(LoanTransaction.class);
        when(t.getId()).thenReturn(id);
        when(t.getTypeOf()).thenReturn(type);
        when(t.isDisbursement()).thenReturn(type == LoanTransactionType.DISBURSEMENT);
        when(t.getTransactionDate()).thenReturn(date);
        when(t.getAmount()).thenReturn(new BigDecimal("100"));
        when(journals.findByLoanTransactionIdAndReversedFalseOrderByIdAsc(id)).thenReturn(List.of());
        return t;
    }

    @Test
    void defaultsBusinessDateAndBlocksDateBeforePostedAccrual() {
        var disbursal = transaction(10L, LoanTransactionType.DISBURSEMENT, business.minusDays(5));
        var accrual = transaction(11L, LoanTransactionType.ACCRUAL, business.minusDays(1));
        when(loan.getLoanTransactions()).thenReturn(List.of(disbursal, accrual));
        var preview = service.preview(1L, false, null);
        assertEquals(business.toString(), preview.get("transactionDate"));
        assertEquals(business.minusDays(1).toString(), preview.get("earliestReversalDate"));
        assertEquals(true, preview.get("canReverse"));
        assertEquals(false, service.preview(1L, false, business.minusDays(3).toString()).get("canReverse"));
    }

    @Test
    void preservesExactCommitteePreparationAndBlocksLegacy() {
        var prep = transaction(8L, LoanTransactionType.COMTE_OTORGAMIENTO, business.minusDays(7));
        var nativeTx = transaction(10L, LoanTransactionType.DISBURSEMENT, business.minusDays(5));
        when(loan.getLoanTransactions()).thenReturn(List.of(prep, nativeTx));
        when(loan.isComitePreProcessed()).thenReturn(true);
        when(committee.preservedTransactionIds(1L)).thenReturn(Set.of(8L));
        when(committee.hasTrackedPreparation(1L)).thenReturn(true);
        var preview = service.preview(1L, false, null);
        assertEquals(true, preview.get("canReverse"));
        assertEquals(1, ((List<?>) preview.get("transactions")).size());
        when(committee.hasTrackedPreparation(1L)).thenReturn(false);
        assertTrue(((List<?>) service.preview(1L, false, null).get("blockers")).contains("legacy.committee.manual.review.required"));
    }

    @Test
    void lastTrancheIncludesActualAccrualButNotEarlierDisbursal() {
        var first = transaction(10L, LoanTransactionType.DISBURSEMENT, business.minusDays(10));
        var last = transaction(20L, LoanTransactionType.DISBURSEMENT, business.minusDays(3));
        var accrual = transaction(21L, LoanTransactionType.ACCRUAL, business.minusDays(1));
        when(loan.isMultiDisburmentLoan()).thenReturn(true);
        when(loan.getLoanTransactions()).thenReturn(List.of(first, last, accrual));
        var preview = service.preview(1L, true, null);
        assertEquals(true, preview.get("canReverse"));
        assertEquals(2, ((List<?>) preview.get("transactions")).size());
    }

    @Test
    void laterUserRepaymentAndClosedStatusBlockUndo() {
        var disbursal = transaction(10L, LoanTransactionType.DISBURSEMENT, business.minusDays(5));
        var repayment = transaction(11L, LoanTransactionType.REPAYMENT, business.minusDays(1));
        when(loan.getLoanTransactions()).thenReturn(List.of(disbursal, repayment));
        assertTrue(((List<?>) service.preview(1L, false, null).get("blockers")).contains("later.activity.transaction.11"));
        when(loan.getStatus()).thenReturn(LoanStatus.CLOSED_OBLIGATIONS_MET);
        assertTrue(((List<?>) service.preview(1L, false, null).get("blockers")).contains("native.active.status.required"));
    }

    @Test
    void requiresFreshPreviewAndRecoveryEvidence() {
        var disbursal = transaction(10L, LoanTransactionType.DISBURSEMENT, business.minusDays(5));
        when(loan.getLoanTransactions()).thenReturn(List.of(disbursal));
        JsonCommand command = mock(JsonCommand.class);
        when(command.stringValueOfParameterNamed("note")).thenReturn("Undo payout");
        assertThrows(RuntimeException.class, () -> service.prepare(loan, command, false));
        var preview = service.preview(1L, false, null);
        when(command.stringValueOfParameterNamed("manifestHash")).thenReturn((String) preview.get("manifestHash"));
        assertThrows(RuntimeException.class, () -> service.prepare(loan, command, false));
        when(command.booleanPrimitiveValueOfParameterNamed("fundsRecovered")).thenReturn(true);
        when(command.stringValueOfParameterNamed("recoveryReference")).thenReturn("BANK-RETURN-1");
        try (var context = service.prepare(loan, command, false)) {
            assertEquals(business, context.date());
            assertTrue(context.selects(10L));
        }
    }

    @Test
    void chosenDateMustPassCutoffAndOfficeClosure() {
        var disbursal = transaction(10L, LoanTransactionType.DISBURSEMENT, business.minusDays(5));
        when(loan.getLoanTransactions()).thenReturn(List.of(disbursal));
        doThrow(new org.apache.fineract.accounting.cutoff.AccountingCutoffViolationException("closed", business)).when(cutoff)
                .assertJournalPersistenceAllowed(business);
        assertTrue(
                ((List<?>) service.preview(1L, false, null).get("blockers")).contains("accounting.date.closed.or.before.native.boundary"));
    }

    @Test
    void incompleteOriginalAccountingManifestIsBlocked() {
        var disbursal = transaction(10L, LoanTransactionType.DISBURSEMENT, business.minusDays(5));
        when(loan.getLoanTransactions()).thenReturn(List.of(disbursal));
        var entry = mock(org.apache.fineract.accounting.journalentry.domain.JournalEntry.class, Answers.RETURNS_DEEP_STUBS);
        when(entry.getId()).thenReturn(100L);
        when(entry.getOffice().getId()).thenReturn(1L);
        when(entry.getCurrencyCode()).thenReturn("USD");
        when(entry.getAmount()).thenReturn(BigDecimal.TEN);
        when(entry.isDebitEntry()).thenReturn(true);
        when(entry.getTransactionDate()).thenReturn(business.minusDays(5));
        when(journals.findByLoanTransactionIdAndReversedFalseOrderByIdAsc(10L)).thenReturn(List.of(entry));
        assertTrue(((List<?>) service.preview(1L, false, null).get("blockers")).contains("original.accounting.manifest.unbalanced"));
    }

    @Test
    void missingNativeJournalsAreAllowedOnlyForExplicitPrepostedCashPayoutOwnership() {
        var tx = transaction(10L, LoanTransactionType.DISBURSEMENT, business.minusDays(1));
        when(loan.getLoanTransactions()).thenReturn(List.of(tx));
        when(loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()).thenReturn(true);
        assertTrue(((List<?>) service.preview(1L, false, null).get("blockers")).contains("original.accounting.provenance.required"));
        when(committee.ownsCashDisbursalAccounting(tx)).thenReturn(true);
        assertFalse(((List<?>) service.preview(1L, false, null).get("blockers")).contains("original.accounting.provenance.required"));
    }

}
