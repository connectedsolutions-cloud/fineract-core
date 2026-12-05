package org.apache.fineract.portfolio.shareaccounts.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.apache.fineract.accounting.financialactivityaccount.domain.FinancialActivityAccountRepositoryWrapper;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.paymentdetail.domain.PaymentDetail;
import org.apache.fineract.portfolio.paymentdetail.service.CashierRoutingContext;
import org.apache.fineract.portfolio.paymentdetail.service.PaymentDetailWritePlatformService;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountTransaction;
import org.apache.fineract.portfolio.savings.domain.SavingsProduct;
import org.apache.fineract.portfolio.savings.service.SavingsAccountDomainService;
import org.apache.fineract.portfolio.shareaccounts.domain.ShareAccount;
import org.apache.fineract.portfolio.shareaccounts.domain.ShareAccountTransaction;
import org.apache.fineract.portfolio.shareproducts.domain.ShareProduct;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class ShareRedemptionSettlementServiceTest {

    @Test
    void creditsOnlyNetProceedsAsInternalTransferAndRetainsConfirmation() {
        var em = mock(EntityManager.class);
        var jdbc = mock(JdbcTemplate.class);
        var security = mock(PlatformSecurityContext.class, RETURNS_DEEP_STUBS);
        var details = mock(PaymentDetailWritePlatformService.class);
        var savings = mock(SavingsAccountDomainService.class);
        var activities = mock(FinancialActivityAccountRepositoryWrapper.class);
        var service = new ShareRedemptionSettlementService(em, jdbc, security, details, savings, activities);
        var account = mock(ShareAccount.class);
        var product = mock(ShareProduct.class);
        var destination = mock(SavingsAccount.class);
        var savingsProduct = mock(SavingsProduct.class);
        var tx = mock(ShareAccountTransaction.class);
        var deposit = mock(SavingsAccountTransaction.class);
        var payment = mock(PaymentDetail.class);
        when(account.getSavingsAccount()).thenReturn(destination);
        when(account.getShareProduct()).thenReturn(product);
        when(product.getAccountingType()).thenReturn(1);
        when(destination.savingsProduct()).thenReturn(savingsProduct);
        when(tx.isRedeemTransaction()).thenReturn(true);
        when(tx.getPurchasedDate()).thenReturn(LocalDate.of(2026, 12, 5));
        when(tx.amount()).thenReturn(new BigDecimal("95"));
        when(tx.getRedemptionConfirmedByUserId()).thenReturn(null);
        when(details.persistPaymentDetail(any())).thenReturn(payment);
        when(deposit.getId()).thenReturn(7L);
        when(security.authenticatedUser().getId()).thenReturn(9L);
        when(savings.handleDeposit(eq(destination), any(), eq(LocalDate.of(2026, 12, 5)), eq(new BigDecimal("95")), eq(payment), eq(true),
                eq(true), eq(false))).thenAnswer(inv -> {
                    assertTrue(CashierRoutingContext.isInternalSettlement());
                    return deposit;
                });
        service.settle(account, tx);
        verify(tx).setRedemptionSavingsTransactionId(7L);
        verify(tx).setRedemptionConfirmedByUserId(9L);
        verify(deposit).setInternalSettlement(true);
        verify(deposit).setFundingBankAccountId(null);
        assertFalse(CashierRoutingContext.isInternalSettlement());
    }

    @Test
    void linkedCreditsCannotBeUndoneOrAdjustedOnSavingsAlone() {
        var jdbc = mock(JdbcTemplate.class);
        var service = new ShareRedemptionSettlementService(mock(EntityManager.class), jdbc, mock(PlatformSecurityContext.class),
                mock(PaymentDetailWritePlatformService.class), mock(SavingsAccountDomainService.class),
                mock(FinancialActivityAccountRepositoryWrapper.class));
        when(jdbc.queryForObject(contains("redemption_savings_transaction_id"), eq(Integer.class), eq(7L))).thenReturn(1);
        assertThrows(GeneralPlatformDomainRuleException.class, () -> service.assertSavingsCorrectionAllowed(7L));
    }

    @Test
    void repeatedNativeJournalCallDoesNotCreateAnotherDeposit() {
        var savings = mock(SavingsAccountDomainService.class);
        var service = new ShareRedemptionSettlementService(mock(EntityManager.class), mock(JdbcTemplate.class),
                mock(PlatformSecurityContext.class), mock(PaymentDetailWritePlatformService.class), savings,
                mock(FinancialActivityAccountRepositoryWrapper.class));
        var tx = mock(ShareAccountTransaction.class);
        when(tx.isRedeemTransaction()).thenReturn(true);
        when(tx.getRedemptionConfirmedByUserId()).thenReturn(9L);
        service.settle(mock(ShareAccount.class), tx);
        verifyNoInteractions(savings);
    }
}
