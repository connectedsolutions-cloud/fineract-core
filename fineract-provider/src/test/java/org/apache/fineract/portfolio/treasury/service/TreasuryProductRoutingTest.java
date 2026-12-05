package org.apache.fineract.portfolio.treasury.service;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.util.*;
import org.apache.fineract.accounting.journalentry.data.*;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.portfolio.paymentdetail.service.PaymentDefaultsContext;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.apache.fineract.portfolio.savings.domain.*;
import org.apache.fineract.portfolio.treasury.domain.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class TreasuryProductRoutingTest {

    final TreasuryMovementService movement = mock(TreasuryMovementService.class);
    final SavingsAccountRepository accounts = mock(SavingsAccountRepository.class);
    final SavingsAccountTransactionRepository transactions = mock(SavingsAccountTransactionRepository.class);
    final TreasuryBankAccountRepository banks = mock(TreasuryBankAccountRepository.class);
    final TreasuryProductLinkService service = new TreasuryProductLinkService(movement, banks, mock(AccountingProcessorHelper.class),
            accounts);

    @Test
    void sourceExactImportDoesNotInventBankCustody() {
        PaymentDefaultsContext.withoutDefaults(() -> {
            service.recordSavings(mock(SavingsDTO.class));
            service.recordLoan(mock(LoanDTO.class));
            return null;
        });
        verifyNoInteractions(movement, accounts, banks);
    }

    @Test
    void allSavingsFamiliesUseSavedSourceWithoutReResolvingMappings() {
        ReflectionTestUtils.setField(service, "transactions", transactions);
        var nativeTx = mock(SavingsAccountTransaction.class);
        when(nativeTx.isCashierRoutingEvaluated()).thenReturn(true);
        when(nativeTx.getFundingBankAccountId()).thenReturn(5L);
        when(transactions.findById(8L)).thenReturn(Optional.of(nativeTx));
        var bank = mock(TreasuryBankAccount.class);
        when(bank.getId()).thenReturn(5L);
        when(banks.findById(5L)).thenReturn(Optional.of(bank));
        var account = mock(SavingsAccount.class);
        when(accounts.findById(7L)).thenReturn(Optional.of(account));
        var dto = mock(SavingsDTO.class);
        when(dto.getSavingsId()).thenReturn(7L);
        when(dto.getCurrencyCode()).thenReturn("USD");
        var tx = mock(SavingsTransactionDTO.class);
        when(tx.getTransactionId()).thenReturn("8");
        when(tx.getOfficeId()).thenReturn(2L);
        when(tx.getAmount()).thenReturn(BigDecimal.TEN);
        var type = mock(org.apache.fineract.portfolio.savings.data.SavingsAccountTransactionEnumData.class);
        when(tx.getTransactionType()).thenReturn(type);
        when(dto.getNewSavingsTransactions()).thenReturn(List.of(tx));
        for (var family : List.of(DepositAccountType.SAVINGS_DEPOSIT, DepositAccountType.FIXED_DEPOSIT,
                DepositAccountType.RECURRING_DEPOSIT)) {
            when(account.depositAccountType()).thenReturn(family);
            when(type.isDeposit()).thenReturn(true);
            when(type.isWithdrawal()).thenReturn(false);
            service.recordSavings(dto);
            when(type.isDeposit()).thenReturn(false);
            when(type.isWithdrawal()).thenReturn(true);
            service.recordSavings(dto);
        }
        verify(movement, times(6)).recordNative(anyString(), anyString(), eq(5L), eq(2L), eq(BigDecimal.TEN), eq("USD"), any(), eq("S8"),
                eq(TreasuryMovementService.LINK_SAVINGS), eq(8L), anyString());
        when(nativeTx.isInternalSettlement()).thenReturn(true);
        service.recordSavings(dto);
        verifyNoMoreInteractions(movement);
    }

    @Test
    void externalBankOverdraftDepositWithdrawalAndUndoKeepNativeOwnership() {
        ReflectionTestUtils.setField(service, "transactions", transactions);
        var nativeTx = mock(SavingsAccountTransaction.class);
        when(nativeTx.isCashierRoutingEvaluated()).thenReturn(true);
        when(nativeTx.getFundingBankAccountId()).thenReturn(5L);
        when(transactions.findById(8L)).thenReturn(Optional.of(nativeTx));
        var bank = mock(TreasuryBankAccount.class);
        when(bank.getId()).thenReturn(5L);
        when(banks.findById(5L)).thenReturn(Optional.of(bank));
        var account = mock(SavingsAccount.class);
        when(account.depositAccountType()).thenReturn(DepositAccountType.SAVINGS_DEPOSIT);
        when(accounts.findById(7L)).thenReturn(Optional.of(account));
        var dto = mock(SavingsDTO.class);
        when(dto.getSavingsId()).thenReturn(7L);
        when(dto.getCurrencyCode()).thenReturn("USD");
        var tx = mock(SavingsTransactionDTO.class);
        when(tx.getTransactionId()).thenReturn("8");
        when(tx.getOfficeId()).thenReturn(2L);
        when(tx.getAmount()).thenReturn(BigDecimal.TEN);
        when(tx.isOverdraftTransaction()).thenReturn(true);
        var date = java.time.LocalDate.of(2026, 12, 5);
        when(tx.getTransactionDate()).thenReturn(date);
        var type = mock(org.apache.fineract.portfolio.savings.data.SavingsAccountTransactionEnumData.class);
        when(tx.getTransactionType()).thenReturn(type);
        when(dto.getNewSavingsTransactions()).thenReturn(List.of(tx));
        when(type.isDeposit()).thenReturn(true);
        service.recordSavings(dto);
        verify(movement).recordNative(TreasuryMovementService.TYPE_SAVINGS_DEPOSIT, "debit", 5L, 2L, BigDecimal.TEN, "USD", date, "S8",
                TreasuryMovementService.LINK_SAVINGS, 8L, "Native savings-family transaction 7");
        when(type.isDeposit()).thenReturn(false);
        when(type.isWithdrawal()).thenReturn(true);
        service.recordSavings(dto);
        verify(movement).recordNative("savings_bank_withdrawal", "credit", 5L, 2L, BigDecimal.TEN, "USD", date, "S8",
                TreasuryMovementService.LINK_SAVINGS, 8L, "Native savings-family transaction 7");
        when(tx.isReversed()).thenReturn(true);
        service.recordSavings(dto);
        verify(movement).reverseNative(TreasuryMovementService.LINK_SAVINGS, 8L);
    }
}
