package org.apache.fineract.portfolio.shareaccounts.service;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.format.DateTimeFormatter;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.accounting.common.AccountingConstants.FinancialActivity;
import org.apache.fineract.accounting.financialactivityaccount.domain.FinancialActivityAccountRepositoryWrapper;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.paymentdetail.service.CashierRoutingContext;
import org.apache.fineract.portfolio.paymentdetail.service.PaymentDefaultsContext;
import org.apache.fineract.portfolio.paymentdetail.service.PaymentDetailWritePlatformService;
import org.apache.fineract.portfolio.savings.service.SavingsAccountDomainService;
import org.apache.fineract.portfolio.shareaccounts.domain.ShareAccount;
import org.apache.fineract.portfolio.shareaccounts.domain.ShareAccountTransaction;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Redeemed shares settle internally into savings; only a later savings withdrawal delivers money. */
@Service
@RequiredArgsConstructor
public class ShareRedemptionSettlementService {

    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private org.apache.fineract.portfolio.savings.domain.SavingsAccountAssembler savingsAssembler;

    private final EntityManager em;
    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final PaymentDetailWritePlatformService details;
    private final SavingsAccountDomainService savings;
    private final FinancialActivityAccountRepositoryWrapper activities;

    @Transactional
    public void prepare(ShareAccount account) {
        if (PaymentDefaultsContext.isSuppressed()) return;
        em.refresh(account, LockModeType.PESSIMISTIC_WRITE);
        if (!account.getClient().getOffice().getHierarchy().startsWith(security.authenticatedUser().getOffice().getHierarchy()))
            throw rule("office", "Share account is outside the operator office scope");
        if (account.status() != 300) throw rule("status", "Only an active, funded share account can be redeemed");
        var destination = account.getSavingsAccount();
        if (destination == null) throw rule("destination", "Link an active savings account before redeeming shares");
        em.refresh(destination, LockModeType.PESSIMISTIC_WRITE);
        savingsAssembler.setHelpers(destination);
        if (!destination.isActive() || destination.depositAccountType().getValue() != 100 || destination.getClient() == null
                || !account.getClientId().equals(destination.getClient().getId())
                || !account.getCurrency().getCode().equals(destination.getCurrency().getCode()))
            throw rule("destination", "Redemption requires active ordinary savings for the same client and currency");
        boolean shareAccounting = account.getShareProduct().getAccountingType() != 1;
        boolean savingsAccounting = destination.savingsProduct().isCashBasedAccountingEnabled()
                || destination.savingsProduct().isAccrualBasedAccountingEnabled();
        if (shareAccounting != savingsAccounting)
            throw rule("accounting", "Share and savings products must have compatible accounting modes");
        em.refresh(account.getShareProduct(), LockModeType.PESSIMISTIC_WRITE);
    }

    @Transactional
    public void settle(ShareAccount account, ShareAccountTransaction transaction) {
        if (PaymentDefaultsContext.isSuppressed() || !transaction.isRedeemTransaction()
                || transaction.getRedemptionConfirmedByUserId() != null)
            return;
        if (CashierRoutingContext.requested() != null)
            throw rule("cashier", "Redemption credits savings; select the cashier only on a later withdrawal");
        if (transaction.amount() == null || transaction.amount().signum() < 0)
            throw rule("amount", "Net redemption proceeds cannot be negative");
        if (account.getShareProduct().getAccountingType() != 1) {
            var clearing = activities.findByFinancialActivityTypeWithNotFoundDetection(FinancialActivity.LIABILITY_TRANSFER.getValue());
            em.lock(clearing, LockModeType.PESSIMISTIC_READ);
            transaction.setRedemptionClearingGlAccountId(clearing.getGlAccount().getId());
        }
        var payment = details.persistPaymentDetail(account.getSavingsAccount().savingsProduct().defaultPaymentDetail("INTERNAL_TRANSFER"));
        transaction.setPaymentDetail(payment);
        transaction.setRedemptionConfirmedByUserId(security.authenticatedUser().getId());
        if (transaction.amount().signum() == 0) {
            em.flush();
            return;
        }
        var deposit = CashierRoutingContext.internalSettlement(() -> savings.handleDeposit(account.getSavingsAccount(),
                DateTimeFormatter.ISO_LOCAL_DATE, transaction.getPurchasedDate(), transaction.amount(), payment, true, true, false));
        deposit.setFundingSourceGlAccountId(transaction.getRedemptionClearingGlAccountId());
        deposit.setFundingBankAccountId(null);
        deposit.setInternalSettlement(true);
        transaction.setRedemptionSavingsTransactionId(deposit.getId());
        em.flush();
    }

    public void assertSavingsCorrectionAllowed(Long transactionId) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM m_share_account_transactions WHERE redemption_savings_transaction_id=?",
                Integer.class, transactionId);
        Integer yield = jdbc.queryForObject("SELECT count(*) FROM m_share_account_yield_settlement WHERE savings_transaction_id=?",
                Integer.class, transactionId);
        if ((count != null && count > 0) || (yield != null && yield > 0))
            throw rule("correction", "A share-settlement credit cannot be adjusted or undone independently of its redeemed shares");
    }

    public void assertShareCorrectionAllowed(Long accountId) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM m_share_account_transactions WHERE account_id=? AND redemption_confirmed_by_user_id IS NOT NULL",
                Integer.class, accountId);
        if (count != null && count > 0) throw rule("correction",
                "This share account has settled redemptions; its settlement must be reconciled before reversing the share history");
    }

    private static GeneralPlatformDomainRuleException rule(String code, String message) {
        return new GeneralPlatformDomainRuleException("error.msg.share.redemption." + code, message);
    }
}
