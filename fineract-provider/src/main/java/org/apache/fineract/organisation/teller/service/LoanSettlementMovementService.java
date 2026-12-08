package org.apache.fineract.organisation.teller.service;

import jakarta.persistence.EntityManager;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.accounting.common.AccountingConstants.CashAccountsForLoan;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.portfolio.loanaccount.data.AccountingBridgeDataDTO;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionType;
import org.apache.fineract.portfolio.paymentdetail.service.CashierRoutingContext;
import org.apache.fineract.portfolio.paymentdetail.service.PaymentDefaultsContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Source-aware custody of native refunds and recovery receipts; native loan accounting remains the sole GL owner. */
@Service
@RequiredArgsConstructor
public class LoanSettlementMovementService {

    private final EntityManager em;
    private final JdbcTemplate jdbc;
    private final LoanCashierMovementService sessions;
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private AccountingProcessorHelper accounting;
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private org.apache.fineract.portfolio.treasury.service.TreasuryProductLinkService treasury;

    public record BankRoute(Long paymentTypeId, Long bankAccountId, String bankName, String currencyCode) {
    }

    public record Options(List<LoanCashierMovementService.Session> sessions, List<LoanCashierMovementService.PaymentMethod> paymentMethods,
            Long requiredCashierId, String currencyCode, List<BankRoute> bankRoutes) {
    }

    @Transactional(readOnly = true)
    public Options options(Long loanId) {
        var base = sessions.options(loanId); // Enforces existing loan read permission and office scope.
        var row = jdbc.queryForMap("SELECT product_id,currency_code FROM m_loan WHERE id=?", loanId);
        Long product = ((Number) row.get("product_id")).longValue();
        var enabled = jdbc.queryForObject("SELECT accounting_type<>1 FROM m_product_loan WHERE id=?", Boolean.class, product);
        List<BankRoute> banks = new ArrayList<>();
        if (Boolean.TRUE.equals(enabled)) for (var method : base.paymentMethods()) {
            var bank = treasury.resolveLoanBank(product, method.id());
            if (bank != null) banks.add(new BankRoute(method.id(), bank.getId(), bank.getName(), bank.getCurrencyCode()));
        }
        // A customer's refund does not inherit committee-disbursal receiving-session constraints.
        return new Options(base.sessions(), base.paymentMethods(), null, (String) row.get("currency_code"), banks);
    }

    public static boolean payout(LoanTransaction tx) {
        return EnumSet.of(LoanTransactionType.REFUND, LoanTransactionType.REFUND_FOR_ACTIVE_LOAN, LoanTransactionType.CREDIT_BALANCE_REFUND)
                .contains(tx.getTypeOf());
    }

    public static boolean supported(LoanTransaction tx) {
        return tx.getTypeOf() == LoanTransactionType.RECOVERY_REPAYMENT || payout(tx) || tx.getTypeOf() == LoanTransactionType.PAYOUT_REFUND
                || tx.getTypeOf() == LoanTransactionType.MERCHANT_ISSUED_REFUND;
    }

    @Transactional
    public void route(AccountingBridgeDataDTO bridge) {
        if (PaymentDefaultsContext.isSuppressed()) return;
        em.flush();
        List<LoanTransaction> settlements = new ArrayList<>();
        Set<Long> cashUndo = new HashSet<>();
        for (var item : bridge.getNewLoanTransactions()) {
            var tx = em.find(LoanTransaction.class, item.getId());
            if (tx != null && supported(tx)) settlements.add(tx);
        }
        for (var tx : settlements) {
            if (tx.isReversed()) {
                var links = jdbc.queryForList("SELECT cashier_id,instrument FROM m_loan_cashier_movement WHERE transaction_id=?",
                        tx.getId());
                for (var link : links) {
                    Long owner = ((Number) link.get("cashier_id")).longValue();
                    if (!payout(tx) && "CASH".equals(link.get("instrument"))) cashUndo.add(owner);
                    sessions.lockProductSession(tx.getLoan().getOfficeId(), owner);
                    if (CashierRoutingContext.requested() != null && !owner.equals(CashierRoutingContext.requested()))
                        throw rule("correction.source", "Keep the original cashier session");
                }
                if (!tx.isCashierRoutingEvaluated()) {
                    Integer inferred = jdbc.queryForObject(
                            "SELECT count(*) FROM m_loan_transaction tx JOIN m_appuser actor ON actor.id=tx.created_by JOIN m_cashiers c ON (c.id=tx.cashier_id OR (tx.cashier_id IS NULL AND c.staff_id=actor.staff_id)) LEFT JOIN m_payment_detail pd ON pd.id=tx.payment_detail_id LEFT JOIN m_payment_type pt ON pt.id=pd.payment_type_id WHERE tx.id=? AND (tx.payment_detail_id IS NULL OR pt.is_cash_payment=TRUE) AND tx.transaction_date>=c.start_date AND (c.end_date IS NULL OR tx.transaction_date<=c.end_date)",
                            Integer.class, tx.getId());
                    if (inferred != null && inferred > 0)
                        throw rule("correction.legacy", "Reconcile historical inferred loan custody before correction");
                }
            }
        }
        for (var tx : settlements) {
            if (tx.isReversed() || tx.isCashierRoutingEvaluated()) continue;
            // Prevent new rows from participating in legacy creator inference during funds checks.
            tx.setCashierRoutingEvaluated(true);
            tx.setCashierId(null);
            em.flush();
            boolean internal = bridge.isAccountTransfer() || CashierRoutingContext.isInternalSettlement() || tx.isInternalSettlement();
            tx.setInternalSettlement(internal);
            if (internal) {
                if (CashierRoutingContext.requested() != null)
                    throw rule("source.internal", "An internal loan settlement does not select a cashier");
                continue;
            }
            Long method = tx.getPaymentDetail() == null ? null : tx.getPaymentDetail().getPaymentType().getId();
            if (bridge.isCashBasedAccountingEnabled() || bridge.isUpfrontAccrualBasedAccountingEnabled()
                    || bridge.isPeriodicAccrualBasedAccountingEnabled()) {
                var gl = accounting.getLinkedGLAccountForLoanProduct(bridge.getLoanProductId(), CashAccountsForLoan.FUND_SOURCE.getValue(),
                        method);
                tx.setFundingSourceGlAccountId(gl.getId());
                var bank = treasury.resolveLoanBank(bridge.getLoanProductId(), method);
                if (bank != null) {
                    if (CashierRoutingContext.requested() != null)
                        throw rule("source.conflict", "The mapped bank transaction cannot also select a cashier");
                    tx.setFundingBankAccountId(bank.getId());
                    continue;
                }
            }
            var selection = sessions.prepare(tx.getLoan(), tx.getPaymentDetail(), CashierRoutingContext.requested(),
                    tx.getTransactionDate(), payout(tx));
            sessions.capture(selection, tx, tx.getAmount());
        }
        em.flush();
        for (Long owner : cashUndo)
            if (sessions.availableCash(owner, settlements.getFirst().getLoan().getCurrencyCode()).signum() < 0)
                throw rule("cash.insufficient", "Undo would leave the original cashier with insufficient cash");
    }

    private static GeneralPlatformDomainRuleException rule(String code, String message) {
        return new GeneralPlatformDomainRuleException("error.msg.loan.refund.cashier." + code, message);
    }
}
