package org.apache.fineract.portfolio.loanaccount.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.apache.fineract.accounting.journalentry.service.JournalEntryWritePlatformService;
import org.apache.fineract.portfolio.comite.domain.LoanCommitteeFundingRepository;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.junit.jupiter.api.Test;

class LoanJournalEntryPosterImplTest {

    final JournalEntryWritePlatformService journals = mock(JournalEntryWritePlatformService.class);
    final LoanCommitteeFundingRepository funding = mock(LoanCommitteeFundingRepository.class);
    final LoanJournalEntryPosterImpl poster = new LoanJournalEntryPosterImpl(journals, funding);
    final LoanTransaction transaction = mock(LoanTransaction.class, RETURNS_DEEP_STUBS);

    private void fundedCash() {
        when(transaction.isDisbursement()).thenReturn(true);
        when(transaction.getId()).thenReturn(20L);
        when(funding.ownsCashDisbursal(20L)).thenReturn(true);
        when(transaction.getCashierId()).thenReturn(6L);
        when(transaction.getPaymentDetail().getPaymentType().getIsCashPayment()).thenReturn(true);
    }

    @Test
    void exactFundedCashDoesNotRepeatOriginationOnEitherPostingOverload() {
        fundedCash();
        poster.postJournalEntriesForLoanTransaction(transaction, false, false);
        poster.postJournalEntriesForLoanTransaction(transaction, false, false, 20L);
        verifyNoInteractions(journals);
    }

    @Test void committeeBankTransferKeepsNativePostingWhenItHasNoCashAllocation() {
        when(transaction.isDisbursement()).thenReturn(true);
        when(transaction.getId()).thenReturn(21L);
        poster.postJournalEntriesForLoanTransaction(transaction, false, false);
        verify(journals).createJournalEntriesForLoanTransaction(transaction, false, false);
    }

    @Test void ordinaryCashWithoutProvenCommitteeOwnershipKeepsNativePosting() {
        when(transaction.isDisbursement()).thenReturn(true);
        when(transaction.getId()).thenReturn(22L);
        poster.postJournalEntriesForLoanTransaction(transaction, false, false, 22L);
        verify(journals).createJournalEntriesForLoanTransaction(transaction, false, false, 22L);
    }

    @Test
    void receiptOwnershipCannotBeUsedToSuppressBankTransferAccounting() {
        fundedCash();
        when(transaction.getPaymentDetail().getPaymentType().getIsCashPayment()).thenReturn(false);
        assertThrows(RuntimeException.class, () -> poster.postJournalEntriesForLoanTransaction(transaction, false, false));
        verifyNoInteractions(journals);
    }

    @Test
    void accrualAndRepaymentPostingStillRunsNormally() {
        poster.postJournalEntriesForLoanTransaction(transaction, false, false);
        verifyNoInteractions(funding);
        verify(journals).createJournalEntriesForLoanTransaction(transaction, false, false);
    }
}
