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
package org.apache.fineract.accounting.journalentry.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.fineract.accounting.cutoff.AccountingCutoffPolicyService;
import org.apache.fineract.accounting.journalentry.domain.*;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

class LoanDisbursalReversalAccountingTest {

    @Mock
    JournalEntryRepository glJournalEntryRepository;
    @Mock
    AccountingCutoffPolicyService cutoffPolicyService;
    @Mock
    AccountingProcessorHelper helper;
    @Mock
    GlVoucherWriteService glVoucherWriteService;
    @InjectMocks
    JournalEntryWritePlatformServiceJpaRepositoryImpl service;
    @Mock
    LoanTransaction transaction;
    @Mock
    Loan loan;
    @Mock(answer = Answers.RETURNS_DEEP_STUBS)
    JournalEntry original;
    LocalDate date = LocalDate.of(2026, 12, 1);
    AutoCloseable mocks;

    @BeforeEach
    void setup() {
        mocks = MockitoAnnotations.openMocks(this);
        org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil.setBusinessDates(new java.util.HashMap<>(
                Map.of(org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType.BUSINESS_DATE, date)));
        when(transaction.getId()).thenReturn(10L);
        when(transaction.getLoan()).thenReturn(loan);
        when(transaction.isReversed()).thenReturn(true);
        when(loan.getId()).thenReturn(1L);
        when(original.getId()).thenReturn(100L);
        when(original.getCurrencyCode()).thenReturn("USD");
        when(original.getAmount()).thenReturn(new BigDecimal("100"));
        when(original.isDebitEntry()).thenReturn(true);
        when(original.getLoanTransactionId()).thenReturn(10L);
        when(original.getEntityType()).thenReturn(1);
        when(original.getEntityId()).thenReturn(1L);
        when(glJournalEntryRepository.findByLoanTransactionIdAndReversedFalseOrderByIdAsc(10L)).thenReturn(List.of(original));
    }

    @org.junit.jupiter.api.AfterEach
    void close() throws Exception {
        org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil.reset();
        mocks.close();
    }

    @Test
    void exactOriginalAccountDateAndOneContraAcrossRepeatedPosting() {
        try (var context = LoanDisbursalReversalContext.open(1L, date, Set.of(10L), Map.of(10L, Set.of(100L)), Set.of())) {
            service.createJournalEntriesForLoanTransaction(transaction, false, false);
            service.createJournalEntriesForLoanTransaction(transaction, false, false);
        }
        ArgumentCaptor<JournalEntry> contra = ArgumentCaptor.forClass(JournalEntry.class);
        verify(helper).persistJournalEntry(contra.capture());
        assertSame(original.getGlAccount(), contra.getValue().getGlAccount());
        assertSame(original.getOffice(), contra.getValue().getOffice());
        assertEquals(date, contra.getValue().getTransactionDate());
        assertFalse(contra.getValue().isDebitEntry());
        verify(original).setReversed(true);
        verify(original).setReversalJournalEntry(contra.getValue());
        verify(glJournalEntryRepository).saveAndFlush(original);
        assertNull(LoanDisbursalReversalContext.current());
    }

    @Test
    void changedOriginalJournalScopeRollsBackRatherThanBroadening() {
        try (var context = LoanDisbursalReversalContext.open(1L, date, Set.of(10L), Map.of(10L, Set.of(101L)), Set.of())) {
            assertThrows(RuntimeException.class, () -> service.createJournalEntriesForLoanTransaction(transaction, false, false));
            verify(helper, never()).persistJournalEntry(any());
        }
    }

    @Test
    void previouslyReversedTransactionDoesNotCreateAnotherContra() {
        try (var context = LoanDisbursalReversalContext.open(1L, date, Set.of(), Map.of(), Set.of(10L))) {
            service.createJournalEntriesForLoanTransaction(transaction, false, false);
            verifyNoInteractions(helper, glJournalEntryRepository);
        }
    }

    @Test
    void refinanceOwnerSuppressionPreventsDuplicateContra() {
        try (var context = LoanDisbursalReversalContext.open(1L, date, Set.of(10L), Map.of(10L, Set.of(100L)), Set.of());
                var refinance = RefinancingJournalContext.reverse(1L, Set.of(1L), Set.of(10L), date)) {
            service.createJournalEntriesForLoanTransaction(transaction, false, false);
            verifyNoInteractions(helper, glJournalEntryRepository);
        }
    }

    @Test
    void replacementAccrualUsesChosenGlDateBeforeAccountingBoundaryCheck() {
        var data = new org.apache.fineract.portfolio.loanaccount.data.AccountingBridgeDataDTO();
        data.setLoanId(1L);
        data.setPeriodicAccrualBasedAccountingEnabled(true);
        var replacement = new org.apache.fineract.portfolio.loanaccount.data.AccountingBridgeLoanTransactionDTO();
        replacement.setId(11L);
        replacement.setDate(date.minusDays(5));
        replacement.setType(new org.apache.fineract.portfolio.loanaccount.data.LoanTransactionEnumData(10L, "accrual", "Accrual"));
        data.setNewLoanTransactions(List.of(replacement));
        when(cutoffPolicyService.shouldGenerateAccountingForBatch(List.of(date))).thenReturn(false);
        try (var context = LoanDisbursalReversalContext.open(1L, date, Set.of(10L), Map.of(), Set.of())) {
            service.createJournalEntriesForLoan(data);
        }
        assertEquals(date, replacement.getDate());
        verify(cutoffPolicyService).shouldGenerateAccountingForBatch(List.of(date));
        verifyNoInteractions(helper);
    }

    @Test
    void bulkReversedAccrualUsesSameExactOriginalContraOnce() {
        var data = new org.apache.fineract.portfolio.loanaccount.data.AccountingBridgeDataDTO();
        data.setLoanId(1L);
        var reversed = new org.apache.fineract.portfolio.loanaccount.data.AccountingBridgeLoanTransactionDTO();
        reversed.setId(10L);
        reversed.setDate(date.minusDays(5));
        reversed.setReversed(true);
        data.setNewLoanTransactions(List.of(reversed));
        try (var context = LoanDisbursalReversalContext.open(1L, date, Set.of(10L), Map.of(10L, Set.of(100L)), Set.of())) {
            service.createJournalEntriesForLoan(data);
            service.createJournalEntriesForLoanTransaction(transaction, false, false);
        }
        ArgumentCaptor<JournalEntry> contra = ArgumentCaptor.forClass(JournalEntry.class);
        verify(helper).persistJournalEntry(contra.capture());
        assertEquals(date, contra.getValue().getTransactionDate());
    }

    @Test void unexpectedPredecessorDerivedPostingRequiresReviewInsteadOfUsingOldDate() {
        when(loan.getId()).thenReturn(2L);
        try(var context=LoanDisbursalReversalContext.open(1L,date,Set.of(10L),Map.of(),Set.of());
            var refinance=RefinancingJournalContext.reverse(1L,Set.of(1L,2L),Set.of(100L),date)) {
            assertThrows(RuntimeException.class,()->service.createJournalEntriesForLoanTransaction(transaction,false,false));
            verifyNoInteractions(helper,glJournalEntryRepository);
        }
    }
}
