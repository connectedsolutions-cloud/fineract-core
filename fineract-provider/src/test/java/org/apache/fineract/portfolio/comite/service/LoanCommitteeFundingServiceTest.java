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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.apache.fineract.accounting.common.AccountingConstants.FinancialActivity;
import org.apache.fineract.accounting.cutoff.AccountingCutoffPolicyService;
import org.apache.fineract.accounting.financialactivityaccount.domain.FinancialActivityAccountRepositoryWrapper;
import org.apache.fineract.accounting.journalentry.domain.GlVoucher;
import org.apache.fineract.accounting.journalentry.domain.JournalEntry;
import org.apache.fineract.accounting.journalentry.domain.JournalEntryRepository;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.accounting.journalentry.service.GlVoucherWriteService;
import org.apache.fineract.accounting.journalentry.service.JournalEntryPersistenceService;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.PortfolioProductType;
import org.apache.fineract.portfolio.comite.domain.LoanCommitteeFundingEntry;
import org.apache.fineract.portfolio.comite.domain.LoanCommitteeFundingOperation;
import org.apache.fineract.portfolio.comite.domain.LoanCommitteeFundingRepository;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepository;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRepository;
import org.apache.fineract.portfolio.treasury.domain.TreasuryBankAccount;
import org.apache.fineract.portfolio.treasury.domain.TreasuryBankAccountRepository;
import org.apache.fineract.portfolio.treasury.domain.TreasuryMovement;
import org.apache.fineract.portfolio.treasury.service.TreasuryMovementCommand;
import org.apache.fineract.portfolio.treasury.service.TreasuryMovementService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

class LoanCommitteeFundingServiceTest {

    @Mock
    LoanCommitteeCashCustodyService cashCustody;
    @Mock
    EntityManager entityManager;
    @Mock
    LoanCommitteeFundingRepository operations;
    @Mock
    LoanRepository loans;
    @Mock
    LoanTransactionRepository transactions;
    @Mock
    JournalEntryRepository journals;
    @Mock
    AccountingProcessorHelper helper;
    @Mock
    JournalEntryPersistenceService persistence;
    @Mock
    GlVoucherWriteService vouchers;
    @Mock(answer = Answers.RETURNS_DEEP_STUBS)
    PlatformSecurityContext security;
    @Mock
    AccountingCutoffPolicyService cutoff;
    @Mock
    TreasuryMovementService treasury;
    @Mock
    TreasuryBankAccountRepository banks;
    @Mock
    FinancialActivityAccountRepositoryWrapper mappings;
    @Mock(answer = Answers.RETURNS_DEEP_STUBS)
    Loan loan;
    @InjectMocks
    LoanCommitteeFundingService service;
    AutoCloseable mocks;
    LocalDate today = LocalDate.of(2026, 12, 1);
    LoanCommitteeFundingOperation op;

    @BeforeEach
    void setup() {
        mocks = MockitoAnnotations.openMocks(this);
        ThreadLocalContextUtil.setBusinessDates(new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, today)));
        when(loan.getId()).thenReturn(10L);
        when(loan.getOfficeId()).thenReturn(1L);
        when(loan.getOffice().getHierarchy()).thenReturn(".1.");
        when(security.authenticatedUser().getOffice().getHierarchy()).thenReturn(".1.");
        when(loans.findById(10L)).thenReturn(Optional.of(loan));
        when(loans.findAllByIdForRefinancingUpdate(List.of(10L))).thenReturn(List.of(loan));
        when(loan.isApproved()).thenReturn(true);
        when(loan.isNotDisbursed()).thenReturn(true);
        when(loan.isComitePreProcessed()).thenReturn(true);
        when(loan.getCurrencyCode()).thenReturn("USD");
        when(loan.getNetDisbursalAmount()).thenReturn(new BigDecimal("100"));
        when(loan.getLoanTransactions()).thenReturn(List.of());
        when(loan.getRepaymentScheduleInstallments()).thenReturn(List.of());
        op = new LoanCommitteeFundingOperation();
        op.setId(77L);
        when(cashCustody.hasReceipt(op)).thenReturn(true);
        op.setScheduleBefore("[]");
        op.setScheduleAfter("[]");
        op.setLoanId(10L);
        op.setOfficeId(1L);
        op.setSessionId(7L);
        op.setFundingMovementId(700L);
        op.setOperationDate(today.minusDays(2));
        op.setReadyDate(today.minusDays(1));
        op.setCurrencyCode("USD");
        op.setAmount(new BigDecimal("100"));
        op.setReadiness("READY_AT_CASHIER");
        when(operations.findFirstByLoanIdOrderByIdDesc(10L)).thenReturn(Optional.of(op));
        when(operations.findByExternalId(anyString())).thenReturn(Optional.empty());
    }

    @AfterEach
    void cleanup() throws Exception {
        ThreadLocalContextUtil.reset();
        mocks.close();
    }

    @Test void legacyPreparationRequiresManualCorrectionWithoutInferringOwnership() {
        when(operations.findFirstByLoanIdOrderByIdDesc(10L)).thenReturn(Optional.empty());
        var view=service.read(10L);
        assertEquals(false,view.get("available"));assertEquals(true,view.get("manualReviewRequired"));
        assertEquals(false,view.get("canReverse"));assertTrue(service.preservedTransactionIds(10L).isEmpty());
        verifyNoInteractions(journals,persistence,treasury);
    }

    @Test
    void onlyExactProspectiveTransactionIdsAreProtectedFromNativeUndo() {
        op.getTransactionIds().addAll(Set.of(91L, 92L, 93L));
        assertEquals(Set.of(91L, 92L, 93L), service.preservedTransactionIds(10L));
        op.setReversed(true);
        assertTrue(service.preservedTransactionIds(10L).isEmpty());
    }

    @Test
    void capturedCashierReadinessOwnsOnlyLoanShareAndDoesNotRepostForwardJournals() {
        op.setReadiness("PREPARED");
        JournalEntry custodyDebit = entry(1L, true, 1000L, "250");
        JournalEntry custodyCredit = entry(2L, false, 2000L, "250");
        JournalEntry cashCredit = entry(3L, false, 1000L, "250");
        JournalEntry ownDebit = entry(4L, true, 3000L, "100");
        when(ownDebit.getEntityId()).thenReturn(10L);
        JournalEntry otherDebit = entry(5L, true, 3000L, "150");
        when(otherDebit.getEntityId()).thenReturn(20L);
        when(journals.findJournalEntries("COMTE-S7-cashierCashReception", PortfolioProductType.LOAN.getValue()))
                .thenReturn(List.of(custodyDebit, custodyCredit));
        when(journals.findJournalEntries("COMTE-S7-disbursementPayableClearing", PortfolioProductType.LOAN.getValue()))
                .thenReturn(List.of(cashCredit, ownDebit, otherDebit));
        service.captureReady(7L, List.of(loan), today);
        assertEquals("READY_AT_CASHIER", op.getReadiness());
        verify(cashCustody).receive(op, today);
        assertEquals(4, op.getEntries().size());
        assertTrue(op.getEntries().stream().allMatch(e -> e.getAmount().compareTo(new BigDecimal("100")) == 0));
        assertTrue(op.getEntries().stream().noneMatch(e -> e.getJournalEntryId().equals(5L)));
        verifyNoInteractions(persistence, treasury);
        verify(cashCredit, never()).setReversed(anyBoolean());
    }

    @Test
    void mismatchedBatchAmountsCannotBecomeReady() {
        op.setReadiness("PREPARED");
        JournalEntry teller = entry(1L, true, 1000L, "250");
        JournalEntry vault = entry(2L, false, 2000L, "250");
        when(journals.findJournalEntries("COMTE-S7-cashierCashReception", PortfolioProductType.LOAN.getValue()))
                .thenReturn(List.of(teller, vault));
        JournalEntry own = entry(4L, true, 3000L, "100");
        when(own.getEntityId()).thenReturn(10L);
        JournalEntry aggregate = entry(3L, false, 1000L, "200");
        when(journals.findJournalEntries("COMTE-S7-disbursementPayableClearing", PortfolioProductType.LOAN.getValue()))
                .thenReturn(List.of(aggregate, own));
        assertThrows(RuntimeException.class, () -> service.captureReady(7L, List.of(loan), today));
        assertEquals("PREPARED", op.getReadiness());
        assertTrue(op.getEntries().isEmpty());
        verifyNoInteractions(persistence, treasury);
    }

    @Test
    void missingCustodyAcknowledgmentCannotPostContraOrBankMovement() {
        seedBalancedManifest();
        JsonCommand command = request(today);
        when(command.booleanObjectValueOfParameterNamed("custodyConfirmed")).thenReturn(false);
        assertThrows(RuntimeException.class, () -> service.reverse(10L, command));
        verifyNoInteractions(persistence, treasury);
        verify(loan, never()).setComitePreProcessed(false);
    }

    @Test
    void futureDateCannotPostContraOrReturn() {
        seedBalancedManifest();
        JsonCommand command = request(today.plusDays(1));
        assertThrows(RuntimeException.class, () -> service.reverse(10L, command));
        verifyNoInteractions(persistence, treasury);
        verify(loan, never()).setComitePreProcessed(false);
    }

    @Test
    void vaultReturnPostsExactOwnedInverseOnceAndKeepsSharedOriginals() {
        seedBalancedManifest();
        preparePosting();
        service.reverse(10L, request(today));
        verify(cashCustody).returnFunds(op);
        ArgumentCaptor<JournalEntry> posted = ArgumentCaptor.forClass(JournalEntry.class);
        verify(persistence, times(6)).saveAndFlush(posted.capture());
        BigDecimal debits = posted.getAllValues().stream().filter(JournalEntry::isDebitEntry).map(JournalEntry::getAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal credits = posted.getAllValues().stream().filter(JournalEntry::isCreditEntry).map(JournalEntry::getAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertEquals(new BigDecimal("300"), debits);
        assertEquals(debits, credits);
        assertTrue(op.getEntries().stream().allMatch(e -> e.getReversalJournalEntryId() != null));
        for (var e : op.getEntries()) {
            JournalEntry original = journals.findById(e.getJournalEntryId()).orElseThrow();
            JournalEntry contra = posted.getAllValues().stream().filter(j -> j.getId().equals(e.getReversalJournalEntryId())).findFirst()
                    .orElseThrow();
            assertEquals(original.getOffice(), contra.getOffice());
            assertEquals(original.getGlAccount(), contra.getGlAccount());
            assertEquals(original.getCurrencyCode(), contra.getCurrencyCode());
            assertEquals(today, contra.getTransactionDate());
            assertEquals(!original.isDebitEntry(), contra.isDebitEntry());
            assertEquals(new BigDecimal("100"), contra.getAmount());
            if (e.isWholeLine()) {
                verify(original).setReversed(true);
                verify(original).setReversalJournalEntry(contra);
            } else {
                verify(original, never()).setReversed(anyBoolean());
            }
        }
        assertEquals("REVERSED", op.getReadiness());
        assertEquals("VAULT", op.getDestination());
        assertEquals("vault-receipt-1", op.getReceiptReference());
        verify(loan, times(1)).setComitePreProcessed(false);
        verifyNoInteractions(treasury);
    }

    @Test
    void bankReturnUsesOneTreasuryVaultToBankMovementWithoutReversingSharedWithdrawal() {
        seedBalancedManifest();
        preparePosting();
        var bank = mock(TreasuryBankAccount.class, Answers.RETURNS_DEEP_STUBS);
        when(bank.isActive()).thenReturn(true);
        when(bank.getCurrencyCode()).thenReturn("USD");
        when(bank.getOffice().getId()).thenReturn(1L);
        when(banks.findById(30L)).thenReturn(Optional.of(bank));
        // The original custody credit is the vault side.
        var vault = journals.findById(6L).orElseThrow().getGlAccount();
        var mapping = mock(org.apache.fineract.accounting.financialactivityaccount.domain.FinancialActivityAccount.class);
        when(mapping.getGlAccount()).thenReturn(vault);
        when(mappings.findByFinancialActivityTypeWithNotFoundDetection(FinancialActivity.CASH_AT_MAINVAULT.getValue())).thenReturn(mapping);
        var movement = mock(TreasuryMovement.class);
        when(movement.getId()).thenReturn(900L);
        when(treasury.post(any(TreasuryMovementCommand.class))).thenReturn(movement);
        JsonCommand command = request(today);
        when(command.stringValueOfParameterNamed("destination")).thenReturn("BANK");
        when(command.stringValueOfParameterNamed("bankReference")).thenReturn("deposit-30-1");
        when(command.longValueOfParameterNamed("bankAccountId")).thenReturn(30L);
        service.reverse(10L, command);
        var posted = ArgumentCaptor.forClass(TreasuryMovementCommand.class);
        verify(treasury, times(1)).post(posted.capture());
        assertEquals(TreasuryMovementService.TYPE_VAULT_TO_BANK, posted.getValue().type());
        assertEquals(new BigDecimal("100"), posted.getValue().amount());
        assertEquals(30L, posted.getValue().bankAccountId());
        assertEquals("deposit-30-1", posted.getValue().bankReference());
        assertEquals(today, posted.getValue().businessDate());
        assertEquals(900L, op.getBankMovementId());
        verifyNoMoreInteractions(treasury);
    }

    @Test
    void identicalRetryReturnsPriorOutcomeAndChangedDestinationIsRejectedWithoutNewPostings() {
        op.setReversed(true);
        op.setReadiness("REVERSED");
        op.setDestination("VAULT");
        op.setReceiptReference("vault-receipt-1");
        op.setNote("Unused allocation returned");
        op.setReversalDate(today);
        op.setVoucherId(80L);
        when(operations.findByExternalId("return-10-1")).thenReturn(Optional.of(op));
        service.reverse(10L, request(today));
        JsonCommand conflict = request(today);
        when(conflict.stringValueOfParameterNamed("destination")).thenReturn("BANK");
        assertThrows(RuntimeException.class, () -> service.reverse(10L, conflict));
        verifyNoInteractions(persistence, treasury);
    }

    @Test
    void changedInstallmentAccrualSnapshotBlocksUndoBeforeAnyContra() {
        seedBalancedManifest();
        op.setScheduleBefore("[{\"installmentNumber\":1,\"interest\":0,\"fee\":0,\"penalty\":0}]");
        assertThrows(RuntimeException.class, () -> service.reverse(10L, request(today)));
        verifyNoInteractions(persistence, treasury);
    }

    private void preparePosting() {
        GlVoucher voucher = mock(GlVoucher.class);
        when(voucher.getId()).thenReturn(80L);
        when(vouchers.createNative(eq("COMITE_FUNDING_REVERSAL"), anyString(), eq("COMITE_FUNDING_OPERATION"), eq("77")))
                .thenReturn(voucher);
        java.util.concurrent.atomic.AtomicLong ids = new java.util.concurrent.atomic.AtomicLong(1000);
        when(persistence.saveAndFlush(any(JournalEntry.class))).thenAnswer(a -> {
            JournalEntry j = a.getArgument(0);
            j.setId(ids.incrementAndGet());
            return j;
        });
    }

    @Test
    void nativeDisbursalRequiresAnUnreturnedReadyAllocationButLeavesDirectLoansUnchanged() {
        service.assertNativeFundingAvailable(10L);
        op.setReversed(true);
        assertThrows(org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException.class,
                () -> service.assertNativeFundingAvailable(10L));
        op.setReversed(false);
        op.setReadiness("PREPARED");
        assertThrows(org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException.class,
                () -> service.assertNativeFundingAvailable(10L));
        when(operations.findFirstByLoanIdOrderByIdDesc(10L)).thenReturn(Optional.empty());
        service.assertNativeFundingAvailable(10L);
        verifyNoInteractions(persistence, treasury);
    }

    @Test
    void changedNetAmountAndTranchePayoutCannotSpendAnUnrelatedAllocation() {
        when(cashCustody.requirePayoutAvailable(op)).thenReturn(6L);
        when(loan.getPrincipal().getAmount()).thenReturn(new BigDecimal("120"));
        assertEquals(6L, service.fundingCashierId(loan, new BigDecimal("120")));
        assertThrows(RuntimeException.class, () -> service.fundingCashierId(loan, new BigDecimal("60")));
        when(loan.isMultiDisburmentLoan()).thenReturn(true);
        assertThrows(RuntimeException.class, () -> service.fundingCashierId(loan, null));
        when(loan.isMultiDisburmentLoan()).thenReturn(false);
        when(loan.getNetDisbursalAmount()).thenReturn(new BigDecimal("99"));
        assertThrows(RuntimeException.class, () -> service.fundingCashierId(loan, null));
    }

    @Test
    void missingOperationalReceiptBlocksReadyAllocationReview() {
        when(cashCustody.hasReceipt(op)).thenReturn(false);
        assertTrue(((List<?>)service.read(10L).get("blockers")).contains("cashier.custody.receipt.missing"));
    }

    private void seedBalancedManifest() {
        when(journals.findAllByIdForDisbursalReversalUpdate(any())).thenAnswer(a -> {
            java.util.Collection<Long> ids=a.getArgument(0);return ids.stream().map(id -> journals.findById(id).orElseThrow()).toList();
        });
        long id=1;
        for(String stage:List.of("PREPARATION","CLEARING","CUSTODY")) {
            for(boolean debit:List.of(true,false)) {
                JournalEntry j=entry(id,debit,id,"100");
                when(journals.findById(id)).thenReturn(Optional.of(j));
                op.getEntries().add(new LoanCommitteeFundingEntry(id,stage,new BigDecimal("100"),"PREPARATION".equals(stage)||("CLEARING".equals(stage)&&debit)));id++;
            }
        }
    }

    private JsonCommand request(LocalDate date) {
        JsonCommand c = mock(JsonCommand.class);
        when(c.longValueOfParameterNamed("bankAccountId")).thenReturn(null);
        when(c.stringValueOfParameterNamed("externalId")).thenReturn("return-10-1");
        when(c.stringValueOfParameterNamed("note")).thenReturn("Unused allocation returned");
        when(c.stringValueOfParameterNamed("receiptReference")).thenReturn("vault-receipt-1");
        when(c.stringValueOfParameterNamed("destination")).thenReturn("VAULT");
        when(c.booleanObjectValueOfParameterNamed("custodyConfirmed")).thenReturn(true);
        when(c.localDateValueOfParameterNamed("transactionDate")).thenReturn(date);
        return c;
    }

    private JournalEntry entry(Long id, boolean debit, Long account, String amount) {
        JournalEntry j = mock(JournalEntry.class, Answers.RETURNS_DEEP_STUBS);
        when(j.getId()).thenReturn(id);
        when(j.isDebitEntry()).thenReturn(debit);
        when(j.isCreditEntry()).thenReturn(!debit);
        when(j.getAmount()).thenReturn(new BigDecimal(amount));
        when(j.getCurrencyCode()).thenReturn("USD");
        when(j.getOffice().getId()).thenReturn(1L);
        when(j.getGlAccount().getId()).thenReturn(account);
        when(j.getGlAccount().getGlCode()).thenReturn("GL-" + account);
        when(j.getTransactionDate()).thenReturn(today.minusDays(2));
        return j;
    }

    @Test
    void recordsOnlyExactFundedCashPayoutAndPreservesNativeHistory() {
        var tx = mock(LoanTransaction.class, org.mockito.Answers.RETURNS_DEEP_STUBS);
        when(tx.getId()).thenReturn(99L);
        when(tx.isDisbursement()).thenReturn(true);
        when(tx.getPaymentDetail().getPaymentType().getIsCashPayment()).thenReturn(true);
        when(tx.getCashierId()).thenReturn(6L);
        when(tx.getTransactionDate()).thenReturn(today);
        when(tx.getAmount()).thenReturn(new BigDecimal("120"));
        when(loan.getPrincipal().getAmount()).thenReturn(new BigDecimal("120"));
        when(cashCustody.requirePayoutAvailable(op)).thenReturn(6L);
        op.setCashierId(6L);
        for (String stage : List.of("PREPARATION", "CUSTODY", "CLEARING")) {
            op.getEntries().add(new LoanCommitteeFundingEntry((long) stage.hashCode(), stage, new BigDecimal("100"), false));
        }
        service.captureCashDisbursal(loan, tx, 6L);
        assertEquals(Set.of(99L), op.getCashDisbursalTransactionIds());
        verify(operations).saveAndFlush(op);
        when(tx.getPaymentDetail().getPaymentType().getIsCashPayment()).thenReturn(false);
        assertThrows(RuntimeException.class, () -> service.captureCashDisbursal(loan, tx, 6L));
        when(tx.getPaymentDetail().getPaymentType().getIsCashPayment()).thenReturn(true);
        op.setReadiness("PREPARED");
        assertThrows(RuntimeException.class, () -> service.captureCashDisbursal(loan, tx, 6L));
    }

}
