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
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.fineract.accounting.common.AccountingConstants.FinancialActivity;
import org.apache.fineract.accounting.cutoff.AccountingCutoffPolicyService;
import org.apache.fineract.accounting.financialactivityaccount.domain.*;
import org.apache.fineract.accounting.glaccount.domain.*;
import org.apache.fineract.accounting.journalentry.domain.*;
import org.apache.fineract.accounting.journalentry.service.*;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.teller.domain.*;
import org.apache.fineract.portfolio.loanaccount.domain.*;
import org.apache.fineract.portfolio.treasury.domain.*;
import org.apache.fineract.portfolio.treasury.service.TreasuryMovementService;
import org.junit.jupiter.api.*;
import org.mockito.*;
import org.springframework.test.util.ReflectionTestUtils;

class LoanRecoveryReceiptServiceTest {

    @Mock
    LoanRecoveryReceiptRepository receipts;
    @Mock
    LoanRecoveryReceiptAllocationRepository allocations;
    @Mock
    LoanRepository loans;
    @Mock
    GLAccountRepository accounts;
    @Mock
    JournalEntryRepository journals;
    @Mock
    JournalEntryPersistenceService persistence;
    @Mock
    GlVoucherWriteService vouchers;
    @Mock
    AccountingProcessorHelper helper;
    @Mock
    FinancialActivityAccountRepositoryWrapper mappings;
    @Mock
    AccountingCutoffPolicyService cutoff;
    @Mock(answer = Answers.RETURNS_DEEP_STUBS)
    PlatformSecurityContext security;
    @Mock
    CashierRepository cashiers;
    @Mock
    CashierTransactionRepository cashierTransactions;
    @Mock
    TreasuryBankAccountRepository banks;
    @Mock
    TreasuryMovementService treasury;
    @Mock
    TreasuryMovementLinkRepository treasuryLinks;
    @Mock
    EntityManager entityManager;
    @Mock(answer = Answers.RETURNS_DEEP_STUBS)
    Loan loan;
    @InjectMocks
    LoanRecoveryReceiptService service;
    AutoCloseable mocks;
    LocalDate business = LocalDate.of(2026, 12, 1);
    GLAccount cash, bank, clearing;

    @BeforeEach
    void setup() {
        mocks = MockitoAnnotations.openMocks(this);
        ThreadLocalContextUtil.setBusinessDates(new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, business)));
        ThreadLocalContextUtil.setTenant(org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant.builder().id(1L)
                .tenantIdentifier("test").name("test").timezoneId("America/El_Salvador").build());
        when(loan.getId()).thenReturn(1L);
        when(loan.getOfficeId()).thenReturn(1L);
        when(loan.getCurrencyCode()).thenReturn("USD");
        when(loan.getCurrency().getDigitsAfterDecimal()).thenReturn(2);
        when(loan.getStatus()).thenReturn(LoanStatus.ACTIVE);
        when(loan.getOffice().getHierarchy()).thenReturn(".1.");
        when(security.authenticatedUser().getOffice().getHierarchy()).thenReturn(".1.");
        when(loans.findById(1L)).thenReturn(Optional.of(loan));
        when(loans.findAllByIdForRefinancingUpdate(List.of(1L))).thenReturn(List.of(loan));
        cash = account(11L, 1);
        bank = account(12L, 1);
        clearing = account(13L, 2);
        var currentDisbursal = nativeTx(10L);
        when(loan.getLoanTransactions()).thenReturn(List.of(currentDisbursal));
        when(accounts.findById(11L)).thenReturn(Optional.of(cash));
        when(accounts.findById(12L)).thenReturn(Optional.of(bank));
        when(accounts.findById(13L)).thenReturn(Optional.of(clearing));
        AtomicLong ids = new AtomicLong(100);
        when(persistence.saveAndFlush(any())).thenAnswer(i -> {
            var j = (JournalEntry) i.getArgument(0);
            ReflectionTestUtils.setField(j, "id", ids.incrementAndGet());
            return j;
        });
        var voucher = mock(GlVoucher.class);
        when(voucher.getId()).thenReturn(1L);
        when(vouchers.createNative(anyString(), anyString(), anyString(), anyString())).thenReturn(voucher);
    }

    @AfterEach
    void cleanup() throws Exception {
        ThreadLocalContextUtil.reset();
        mocks.close();
    }

    GLAccount account(Long id, int type) {
        var a = mock(GLAccount.class);
        when(a.getId()).thenReturn(id);
        when(a.getType()).thenReturn(type);
        when(a.isDetailAccount()).thenReturn(true);
        return a;
    }

    LoanTransaction nativeTx(Long id) {
        var t = mock(LoanTransaction.class);
        when(t.getId()).thenReturn(id);
        when(t.isDisbursement()).thenReturn(true);
        when(t.getTransactionDate()).thenReturn(business.minusDays(2));
        return t;
    }

    JournalEntry original(Long nativeId, GLAccount source, BigDecimal amount, boolean debit) {
        var j = mock(JournalEntry.class);
        when(j.getLoanTransactionId()).thenReturn(nativeId);
        when(j.getGlAccount()).thenReturn(source);
        when(j.getAmount()).thenReturn(amount);
        when(j.isDebitEntry()).thenReturn(debit);
        return j;
    }

    LoanRecoveryReceipt receipt(Long id, Long origin, String amount, String instrument) {
        var r = new LoanRecoveryReceipt();
        ReflectionTestUtils.setField(r, "id", id);
        r.setLoanId(1L);
        r.setNativeDisbursalTransactionId(origin);
        r.setNativeAttemptTransactionId(10L);
        r.setReceiptDate(business.minusDays(1));
        r.setCurrencyCode("USD");
        r.setOfficeId(1L);
        r.setAmount(new BigDecimal(amount));
        r.setInstrument(instrument);
        r.setStatus("CHEQUE".equals(instrument) ? "PENDING_CLEARANCE" : "RECEIVED");
        r.setReference("RECEIPT-" + id);
        r.setAssetAccountId(11L);
        r.setClearingAccountId(13L);
        r.setJournalTransactionId("LREC" + id);
        r.setVoucherId(1L);
        var debit = mock(JournalEntry.class, Answers.RETURNS_DEEP_STUBS);
        var credit = mock(JournalEntry.class, Answers.RETURNS_DEEP_STUBS);
        for (var j : List.of(debit, credit)) {
            when(j.getEntityId()).thenReturn(1L);
            when(j.getOffice().getId()).thenReturn(1L);
            when(j.getCurrencyCode()).thenReturn("USD");
            when(j.getVoucher().getId()).thenReturn(1L);
            when(j.getAmount()).thenReturn(r.getAmount());
        }
        when(debit.getId()).thenReturn(id * 100 + 1);
        when(credit.getId()).thenReturn(id * 100 + 2);
        when(debit.isDebitEntry()).thenReturn(true);
        when(debit.getGlAccount()).thenReturn(cash);
        when(credit.getGlAccount()).thenReturn(clearing);
        when(journals.findJournalEntries("LREC" + id, 1)).thenReturn(List.of(debit, credit));
        return r;
    }

    @Test
    void optionalProofNullIsAllowedButCrossLoanFuturePendingAndConsumedAreRejected() {
        assertNull(service.validateProof(1L, null, business, Set.of(10L)));
        verifyNoInteractions(receipts);
        var r = receipt(1L, 10L, "100", "CASH");
        when(receipts.findById(1L)).thenReturn(Optional.of(r));
        r.setLoanId(2L);
        assertThrows(RuntimeException.class, () -> service.validateProof(1L, 1L, business, Set.of(10L)));
        r.setLoanId(1L);
        r.setReceiptDate(business.plusDays(1));
        assertThrows(RuntimeException.class, () -> service.validateProof(1L, 1L, business, Set.of(10L)));
        r.setReceiptDate(business);
        r.setStatus("PENDING_CLEARANCE");
        assertThrows(RuntimeException.class, () -> service.validateProof(1L, 1L, business, Set.of(10L)));
        r.setStatus("RECEIVED");
        r.setConsumedAmount(r.getAmount());
        assertThrows(RuntimeException.class, () -> service.validateProof(1L, 1L, business, Set.of(10L)));
    }

    @Test
    void autoAllocationUsesNetOriginalFundRestorationAndCapsExcessInClearing() {
        var r = receipt(1L, 10L, "600", "CASH");
        when(receipts.findByLoanIdOrderByIdAsc(1L)).thenReturn(List.of(r));
        var plan = service.plan(loan, List.of(nativeTx(10L)),
                List.of(original(10L, cash, new BigDecimal("500"), false), original(11L, cash, new BigDecimal("20"), true)), business);
        assertEquals(new BigDecimal("480"), plan.restoredAmount());
        assertEquals(new BigDecimal("480"), plan.allocations().getFirst().amount());
        assertEquals(BigDecimal.ZERO, plan.unrecordedAmount());
        assertTrue(plan.blockers().isEmpty());
    }

    @Test
    void fullAndLastTrancheReconcileOnlyReceiptsOwnedBySelectedOrigins() {
        var a = receipt(1L, 10L, "100", "CASH");
        var b = receipt(2L, 20L, "50", "BANK_TRANSFER");
        when(receipts.findByLoanIdOrderByIdAsc(1L)).thenReturn(List.of(a, b));
        var originals = List.of(original(10L, cash, new BigDecimal("100"), false), original(20L, bank, new BigDecimal("200"), false));
        var full = service.plan(loan, List.of(nativeTx(10L), nativeTx(20L)), originals, business);
        assertEquals(2, full.allocations().size());
        assertEquals(new BigDecimal("150"), full.unrecordedAmount());
        var last = service.plan(loan, List.of(nativeTx(20L)), originals.stream().filter(j -> j.getLoanTransactionId().equals(20L)).toList(),
                business);
        assertEquals(List.of(1L, 2L), last.allocations().stream().map(LoanDisbursalReversalContext.RecoveryAllocation::receiptId).toList());
        assertEquals(12L, last.allocations().getFirst().fundSourceAccountId());
    }

    @Test
    void pendingChequeDoesNotCountAsCashOrAllocateToUndo() {
        var cheque = receipt(1L, 10L, "100", "CHEQUE");
        when(receipts.findByLoanIdOrderByIdAsc(1L)).thenReturn(List.of(cheque));
        var plan = service.plan(loan, List.of(nativeTx(10L)), List.of(original(10L, cash, new BigDecimal("100"), false)), business);
        assertTrue(plan.allocations().isEmpty());
        assertEquals(new BigDecimal("100"), plan.unrecordedAmount());
    }

    @Test
    void receiptAfterSelectedUndoDateBlocksInsteadOfBeingIgnored() {
        var r = receipt(1L, 10L, "100", "CASH");
        r.setReceiptDate(business);
        when(receipts.findByLoanIdOrderByIdAsc(1L)).thenReturn(List.of(r));
        var plan = service.plan(loan, List.of(nativeTx(10L)), List.of(original(10L, cash, new BigDecimal("100"), false)),
                business.minusDays(1));
        assertTrue(plan.blockers().contains("recovery.receipt.after.undo.date"));
    }

    @Test
    void selectedProofIsNotNeededForAutomaticSameCashClearingBridgeAndCannotBeConsumedTwice() {
        var r = receipt(1L, 10L, "100", "CASH");
        when(receipts.findById(1L)).thenReturn(Optional.of(r));
        try (var context = LoanDisbursalReversalContext.open(1L, business, Set.of(10L), Map.of(), Set.of())) {
            context.attachRecovery(List
                    .of(new LoanDisbursalReversalContext.RecoveryAllocation(1L, 10L, new BigDecimal("100"), 11L, "R1", "CASH", business)),
                    null, "hash");
            service.apply(loan, context);
            var posted = ArgumentCaptor.forClass(JournalEntry.class);
            verify(persistence, times(2)).saveAndFlush(posted.capture());
            assertEquals(13L, posted.getAllValues().get(0).getGlAccount().getId());
            assertTrue(posted.getAllValues().get(0).isDebitEntry());
            assertEquals(11L, posted.getAllValues().get(1).getGlAccount().getId());
            assertFalse(posted.getAllValues().get(1).isDebitEntry());
            assertEquals(new BigDecimal("100"), r.getConsumedAmount());
            when(allocations.existsByReceiptIdAndUndoHashAndNativeDisbursalTransactionId(1L, "hash", 10L)).thenReturn(true);
            assertThrows(RuntimeException.class, () -> service.apply(loan, context));
        }
    }

    @Test
    void bankReceiptPostsActualAssetAndClearingImmediatelyAndRecordsRealReferenceOnce() {
        var tx = nativeTx(10L);
        when(loan.getLoanTransactions()).thenReturn(List.of(tx));
        var bankAccount = mock(TreasuryBankAccount.class);
        when(bankAccount.isActive()).thenReturn(true);
        when(bankAccount.getCurrencyCode()).thenReturn("USD");
        when(bankAccount.getGlAccount()).thenReturn(bank);
        when(banks.findById(5L)).thenReturn(Optional.of(bankAccount));
        var mapping = mock(FinancialActivityAccount.class);
        when(mapping.getGlAccount()).thenReturn(clearing);
        when(mappings.findByFinancialActivityTypeWithNotFoundDetection(FinancialActivity.LOAN_DISBURSAL_RECOVERY_CLEARING.getValue()))
                .thenReturn(mapping);
        when(receipts.saveAndFlush(any())).thenAnswer(i -> {
            var r = (LoanRecoveryReceipt) i.getArgument(0);
            ReflectionTestUtils.setField(r, "id", 1L);
            return r;
        });
        JsonCommand command = mock(JsonCommand.class);
        when(command.stringValueOfParameterNamed("externalId")).thenReturn("receipt-bank-1");
        when(command.stringValueOfParameterNamed("instrument")).thenReturn("BANK_TRANSFER");
        when(command.stringValueOfParameterNamed("reference")).thenReturn("BANK-REF-123");
        when(command.stringValueOfParameterNamed("note")).thenReturn("Confirmed bank credit");
        when(command.bigDecimalValueOfParameterNamed("amount")).thenReturn(new BigDecimal("100"));
        when(command.localDateValueOfParameterNamed("transactionDate")).thenReturn(business);
        when(command.longValueOfParameterNamed("cashierId")).thenReturn(null);
        when(command.longValueOfParameterNamed("bankAccountId")).thenReturn(5L);
        when(command.booleanObjectValueOfParameterNamed("custodyConfirmed")).thenReturn(true);
        service.record(1L, command);
        var posted = ArgumentCaptor.forClass(JournalEntry.class);
        verify(persistence, times(2)).saveAndFlush(posted.capture());
        assertSame(bank, posted.getAllValues().get(0).getGlAccount());
        assertTrue(posted.getAllValues().get(0).isDebitEntry());
        assertSame(clearing, posted.getAllValues().get(1).getGlAccount());
        assertFalse(posted.getAllValues().get(1).isDebitEntry());
        verify(treasury).recordNative(eq("loan_disbursal_recovery"), eq("debit"), eq(5L), eq(1L), eq(new BigDecimal("100")), eq("USD"),
                eq(business), eq("LREC1"), eq("loan_recovery_receipt"), eq(1L), anyString(), eq("BANK-REF-123"));
        verifyNoInteractions(cashierTransactions);
    }

    @Test
    void oldNativeAttemptCannotBeSelectedAsProof() {
        var r = receipt(1L, 10L, "100", "CASH");
        r.setNativeAttemptTransactionId(5L);
        when(receipts.findById(1L)).thenReturn(Optional.of(r));
        assertThrows(RuntimeException.class, () -> service.validateProof(1L, 1L, business, Set.of(20L)));
    }

    @Test
    void independentlyChangedReceiptAccountingBlocksFinancialAllocation() {
        var r = receipt(1L, 10L, "100", "CASH");
        when(receipts.findByLoanIdOrderByIdAsc(1L)).thenReturn(List.of(r));
        when(journals.findJournalEntries("LREC1", 1)).thenReturn(List.of());
        var plan = service.plan(loan, List.of(nativeTx(10L)), List.of(original(10L, cash, new BigDecimal("100"), false)), business);
        assertTrue(plan.allocations().isEmpty());
        assertTrue(plan.blockers().contains("recovery.receipt.accounting.changed"));
    }

    private JsonCommand cashierCommand(String instrument) {
        var currentDisbursal = nativeTx(10L);
        when(loan.getLoanTransactions()).thenReturn(List.of(currentDisbursal));
        var cashier = mock(Cashier.class, Answers.RETURNS_DEEP_STUBS);
        when(cashier.getId()).thenReturn(7L);
        when(cashier.getTeller().getOffice().getId()).thenReturn(1L);
        when(cashier.getTeller().getStatus()).thenReturn(300);
        when(cashier.getStartDate()).thenReturn(business.minusDays(1));
        when(cashier.getEndDate()).thenReturn(null);
        when(cashier.getTeller().getStartDate()).thenReturn(null);
        when(cashier.getTeller().getEndDate()).thenReturn(null);
        when(cashier.getClosingBalance()).thenReturn(null);
        when(cashier.getIsFullDay()).thenReturn(true);
        when(security.authenticatedUser().getStaff().getId()).thenReturn(9L);
        when(cashiers.findByStaffIdForRefinancingUpdate(9L)).thenReturn(List.of(cashier));
        var cashMapping = mock(FinancialActivityAccount.class);
        when(cashMapping.getGlAccount()).thenReturn(cash);
        var clearingMapping = mock(FinancialActivityAccount.class);
        when(clearingMapping.getGlAccount()).thenReturn(clearing);
        when(mappings.findByFinancialActivityTypeWithNotFoundDetection(102)).thenReturn(cashMapping);
        when(mappings.findByFinancialActivityTypeWithNotFoundDetection(203)).thenReturn(clearingMapping);
        when(receipts.saveAndFlush(any())).thenAnswer(a -> {
            var receipt = (LoanRecoveryReceipt) a.getArgument(0);
            ReflectionTestUtils.setField(receipt, "id", 1L);
            return receipt;
        });
        var command = mock(JsonCommand.class);
        when(command.stringValueOfParameterNamed("externalId")).thenReturn("cashier-receipt-1");
        when(command.stringValueOfParameterNamed("instrument")).thenReturn(instrument);
        when(command.stringValueOfParameterNamed("reference")).thenReturn("CASH-REF-1");
        when(command.stringValueOfParameterNamed("note")).thenReturn("Actual received instrument");
        when(command.bigDecimalValueOfParameterNamed("amount")).thenReturn(new BigDecimal("100"));
        when(command.localDateValueOfParameterNamed("transactionDate")).thenReturn(business);
        when(command.longValueOfParameterNamed("bankAccountId")).thenReturn(null);
        when(command.longValueOfParameterNamed("cashierId")).thenReturn(7L);
        when(command.booleanObjectValueOfParameterNamed("custodyConfirmed")).thenReturn(true);
        return command;
    }

    @Test
    void cashReceiptPostsRealCashAndLoanLinkedCashierInwardExactlyOnce() {
        service.record(1L, cashierCommand("CASH"));
        var posted = ArgumentCaptor.forClass(JournalEntry.class);
        verify(persistence, times(2)).saveAndFlush(posted.capture());
        assertSame(cash, posted.getAllValues().get(0).getGlAccount());
        assertTrue(posted.getAllValues().get(0).isDebitEntry());
        assertSame(clearing, posted.getAllValues().get(1).getGlAccount());
        assertFalse(posted.getAllValues().get(1).isDebitEntry());
        var event = ArgumentCaptor.forClass(CashierTransaction.class);
        verify(cashierTransactions).saveAndFlush(event.capture());
        assertEquals(103, event.getValue().getTxnType());
        assertEquals("loan account", event.getValue().getEntityType());
        assertEquals(1L, event.getValue().getEntityId());
        verifyNoInteractions(treasury);
    }

    @Test
    void chequeReceiptStaysPendingWithoutCashBalanceOrGl() {
        service.record(1L, cashierCommand("CHEQUE"));
        verifyNoInteractions(persistence, cashierTransactions, treasury);
        var saved = ArgumentCaptor.forClass(LoanRecoveryReceipt.class);
        verify(receipts, times(2)).saveAndFlush(saved.capture());
        assertEquals("PENDING_CLEARANCE", saved.getValue().getStatus());
        assertNull(saved.getValue().getAssetAccountId());
    }

    @Test
    void missingClearingMappingBlocksActualReceiptBeforeAnyPosting() {
        var command = cashierCommand("CASH");
        when(mappings.findByFinancialActivityTypeWithNotFoundDetection(203)).thenThrow(
                new org.apache.fineract.accounting.financialactivityaccount.exception.FinancialActivityAccountNotFoundException(203));
        assertThrows(RuntimeException.class, () -> service.record(1L, command));
        verifyNoInteractions(persistence, cashierTransactions, treasury);
    }

    @Test
    void oneReceiptCanReconcileLastTrancheThenEarlierFullUndoWithoutDoubleCash() {
        var first = nativeTx(10L);
        var last = nativeTx(20L);
        when(loan.getLoanTransactions()).thenReturn(List.of(first, last));
        var r = receipt(1L, 20L, "1000", "CASH");
        when(receipts.findByLoanIdOrderByIdAsc(1L)).thenReturn(List.of(r));
        when(receipts.findById(1L)).thenReturn(Optional.of(r));
        var lastPlan = service.plan(loan, List.of(last), List.of(original(20L, cash, new BigDecimal("500"), false)), business);
        assertEquals(new BigDecimal("500"), lastPlan.allocations().getFirst().amount());
        try (var context = LoanDisbursalReversalContext.open(1L, business, Set.of(20L), Map.of(), Set.of())) {
            context.attachRecovery(lastPlan.allocations(), null, "lastHash");
            service.apply(loan, context);
        }
        assertEquals(new BigDecimal("500"), r.remaining());
        when(loan.getLoanTransactions()).thenReturn(List.of(first));
        var earlierPlan = service.plan(loan, List.of(first), List.of(original(10L, cash, new BigDecimal("500"), false)), business);
        assertEquals(new BigDecimal("500"), earlierPlan.allocations().getFirst().amount());
        try (var context = LoanDisbursalReversalContext.open(1L, business, Set.of(10L), Map.of(), Set.of())) {
            context.attachRecovery(earlierPlan.allocations(), null, "fullHash");
            service.apply(loan, context);
        }
        assertEquals(BigDecimal.ZERO, r.remaining());
        verify(allocations, times(2)).saveAndFlush(any());
        var entries = ArgumentCaptor.forClass(JournalEntry.class);
        verify(persistence, times(4)).saveAndFlush(entries.capture());
        var cashCredits = entries.getAllValues().stream().filter(j -> !j.isDebitEntry() && j.getGlAccount().getId().equals(11L))
                .map(JournalEntry::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertEquals(new BigDecimal("1000"), cashCredits);
    }

    @Test
    void oldAttemptIsExcludedAndOutstandingReceiptBlocksRedisbursement() {
        var r = receipt(1L, 10L, "100", "CASH");
        when(receipts.findByLoanIdOrderByIdAsc(1L)).thenReturn(List.of(r));
        var next = nativeTx(30L);
        when(loan.getLoanTransactions()).thenReturn(List.of(next));
        var plan = service.plan(loan, List.of(next), List.of(original(30L, cash, new BigDecimal("100"), false)), business);
        assertTrue(plan.allocations().isEmpty());
        assertEquals(new BigDecimal("100"), plan.unrecordedAmount());
        assertThrows(RuntimeException.class, () -> service.assertNoOutstandingReceipts(1L));
    }

    @Test
    void fullMixedSourceUndoSplitsReceiptIntoExactSourceBridges() {
        var first = nativeTx(10L);
        var last = nativeTx(20L);
        when(loan.getLoanTransactions()).thenReturn(List.of(first, last));
        var r = receipt(1L, 20L, "300", "CASH");
        when(receipts.findByLoanIdOrderByIdAsc(1L)).thenReturn(List.of(r));
        when(receipts.findById(1L)).thenReturn(Optional.of(r));
        var plan = service.plan(loan, List.of(first, last),
                List.of(original(10L, cash, new BigDecimal("100"), false), original(20L, bank, new BigDecimal("200"), false)), business);
        assertEquals(2, plan.allocations().size());
        try (var context = LoanDisbursalReversalContext.open(1L, business, Set.of(10L, 20L), Map.of(), Set.of())) {
            context.attachRecovery(plan.allocations(), null, "mixedHash");
            service.apply(loan, context);
        }
        assertEquals(BigDecimal.ZERO, r.remaining());
        var applied = ArgumentCaptor.forClass(LoanRecoveryReceiptAllocation.class);
        verify(allocations, times(2)).saveAndFlush(applied.capture());
        assertEquals(List.of(11L, 12L),
                applied.getAllValues().stream().map(LoanRecoveryReceiptAllocation::getFundSourceAccountId).toList());
    }
}
