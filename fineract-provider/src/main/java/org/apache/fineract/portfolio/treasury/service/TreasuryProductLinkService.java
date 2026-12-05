package org.apache.fineract.portfolio.treasury.service;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.accounting.common.AccountingConstants.CashAccountsForLoan;
import org.apache.fineract.accounting.common.AccountingConstants.CashAccountsForSavings;
import org.apache.fineract.accounting.glaccount.domain.GLAccount;
import org.apache.fineract.accounting.journalentry.data.LoanDTO;
import org.apache.fineract.accounting.journalentry.data.LoanTransactionDTO;
import org.apache.fineract.accounting.journalentry.data.SavingsDTO;
import org.apache.fineract.accounting.journalentry.data.SavingsTransactionDTO;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountRepository;
import org.apache.fineract.portfolio.treasury.domain.TreasuryBankAccount;
import org.apache.fineract.portfolio.treasury.domain.TreasuryBankAccountRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class TreasuryProductLinkService {

    private final TreasuryMovementService treasuryMovementService;
    private final TreasuryBankAccountRepository bankAccountRepository;
    private final AccountingProcessorHelper accountingProcessorHelper;
    private final SavingsAccountRepository savingsAccountRepository;
    @org.springframework.beans.factory.annotation.Autowired
    private org.apache.fineract.portfolio.savings.domain.SavingsAccountTransactionRepository transactions;

    public TreasuryBankAccount resolveSavingsBank(Long productId, Long methodId) {
        var gl = accountingProcessorHelper.getLinkedGLAccountForSavingsProduct(productId,
                CashAccountsForSavings.SAVINGS_REFERENCE.getValue(), methodId);
        var bank = bankAccountRepository.findByGlAccountId(gl.getId()).orElse(null);
        if (bank != null && !bank.isActive())
            throw new org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException(
                    "error.msg.treasury.bank.inactive", "The mapped treasury bank account is inactive");
        return bank;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRepository loanTransactions;

    public TreasuryBankAccount resolveLoanBank(Long productId, Long methodId) {
        var gl = accountingProcessorHelper.getLinkedGLAccountForLoanProduct(productId, CashAccountsForLoan.FUND_SOURCE.getValue(),
                methodId);
        var bank = bankAccountRepository.findByGlAccountId(gl.getId()).orElse(null);
        if (bank != null && !bank.isActive())
            throw new org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException(
                    "error.msg.treasury.bank.inactive", "The mapped treasury bank is inactive");
        return bank;
    }

    @Transactional
    public void recordSavings(SavingsDTO savings) {
        if (org.apache.fineract.portfolio.paymentdetail.service.PaymentDefaultsContext.isSuppressed()) return;
        if (savings == null || savings.getNewSavingsTransactions() == null) {
            return;
        }
        SavingsAccount account = savingsAccountRepository.findById(savings.getSavingsId()).orElse(null);
        if (account == null) {
            return;
        }
        DepositAccountType depositType = account.depositAccountType();
        for (SavingsTransactionDTO transaction : savings.getNewSavingsTransactions()) {
            if (transaction.isAccountTransfer() || transaction.isOverdraftTransaction() || transaction.getTransactionId() == null) {
                continue;
            }
            Long entityId = Long.valueOf(transaction.getTransactionId());
            var nativeTx = transactions == null ? null : transactions.findById(entityId).orElse(null);
            if (nativeTx != null && (nativeTx.isInternalSettlement() || nativeTx.isReversalTransaction())) continue;

            String journalTransactionId = AccountingProcessorHelper.SAVINGS_TRANSACTION_IDENTIFIER + transaction.getTransactionId();
            if (transaction.isReversed()) {
                treasuryMovementService.reverseNative(TreasuryMovementService.LINK_SAVINGS, entityId);
                continue;
            }
            TreasuryBankAccount bank;
            if (nativeTx != null && nativeTx.isCashierRoutingEvaluated()) {
                bank = nativeTx.getFundingBankAccountId() == null ? null
                        : bankAccountRepository.findById(nativeTx.getFundingBankAccountId()).orElse(null);
            } else
                bank = resolveSavingsBank(savings.getSavingsProductId(), transaction.getPaymentTypeId());
            if (bank == null) {
                continue;
            }
            String kind = null;
            String direction = null;
            if (transaction.getTransactionType().isDeposit()) {
                kind = depositType.isFixedDeposit() ? "fixed_deposit_funding"
                        : depositType.isRecurringDeposit() ? "recurring_deposit_contribution"
                                : TreasuryMovementService.TYPE_SAVINGS_DEPOSIT;
                direction = TreasuryMovementService.DIRECTION_DEBIT;
            } else if (transaction.getTransactionType().isWithdrawal()) {
                kind = depositType.isFixedDeposit() ? TreasuryMovementService.TYPE_FD_PAYOUT
                        : depositType.isRecurringDeposit() ? "recurring_deposit_payout" : "savings_bank_withdrawal";
                direction = TreasuryMovementService.DIRECTION_CREDIT;
            }
            if (kind != null) treasuryMovementService.recordNative(kind, direction, bank.getId(), transaction.getOfficeId(),
                    transaction.getAmount(), savings.getCurrencyCode(), transaction.getTransactionDate(), journalTransactionId,
                    TreasuryMovementService.LINK_SAVINGS, entityId, "Native savings-family transaction " + savings.getSavingsId());
        }
    }

    @Transactional
    public void recordLoan(LoanDTO loan) {
        if (org.apache.fineract.portfolio.paymentdetail.service.PaymentDefaultsContext.isSuppressed()) return;
        if (loan == null || loan.getNewLoanTransactions() == null) {
            return;
        }
        for (LoanTransactionDTO transaction : loan.getNewLoanTransactions()) {
            if (transaction.isAccountTransfer() || transaction.getTransactionId() == null || transaction.getTransactionType() == null
                    || !(transaction.getTransactionType().isRepayment() || transaction.getTransactionType().isRefund()
                            || transaction.getTransactionType().isRefundForActiveLoans()
                            || transaction.getTransactionType().isCreditBalanceRefund() || transaction.getTransactionType().isPayoutRefund()
                            || transaction.getTransactionType().isMerchantIssuedRefund()
                            || transaction.getTransactionType().isRecoveryRepayment())) {
                continue;
            }
            Long entityId = Long.valueOf(transaction.getTransactionId());
            String journalTransactionId = AccountingProcessorHelper.LOAN_TRANSACTION_IDENTIFIER + transaction.getTransactionId();
            if (transaction.isReversed()) {
                treasuryMovementService.reverseNative(TreasuryMovementService.LINK_LOAN, entityId);
                continue;
            }
            boolean refund = transaction.getTransactionType().isRefund() || transaction.getTransactionType().isRefundForActiveLoans()
                    || transaction.getTransactionType().isCreditBalanceRefund() || transaction.getTransactionType().isPayoutRefund()
                    || transaction.getTransactionType().isMerchantIssuedRefund();
            boolean payout = transaction.getTransactionType().isRefund() || transaction.getTransactionType().isRefundForActiveLoans()
                    || transaction.getTransactionType().isCreditBalanceRefund();
            var nativeTx = loanTransactions == null ? null : loanTransactions.findById(entityId).orElse(null);
            if (nativeTx != null && nativeTx.isInternalSettlement()) continue;
            TreasuryBankAccount bank;
            if ((refund || transaction.getTransactionType().isRecoveryRepayment()) && nativeTx != null
                    && nativeTx.isCashierRoutingEvaluated())
                bank = nativeTx.getFundingBankAccountId() == null ? null
                        : bankAccountRepository.findById(nativeTx.getFundingBankAccountId()).orElse(null);
            else {
                GLAccount fundSource = accountingProcessorHelper.getLinkedGLAccountForLoanProduct(loan.getLoanProductId(),
                        CashAccountsForLoan.FUND_SOURCE.getValue(), transaction.getPaymentTypeId());
                bank = bankFor(fundSource);
            }
            if (bank == null) {
                continue;
            }
            BigDecimal amount = transaction.getAmount();
            treasuryMovementService.recordNative(
                    refund ? (payout ? "loan_customer_refund" : "loan_returned_funds") : TreasuryMovementService.TYPE_LOAN_REPAYMENT,
                    payout ? TreasuryMovementService.DIRECTION_CREDIT : TreasuryMovementService.DIRECTION_DEBIT, bank.getId(),
                    transaction.getOfficeId(), amount, loan.getCurrencyCode(), transaction.getTransactionDate(), journalTransactionId,
                    TreasuryMovementService.LINK_LOAN, entityId, "Loan repayment " + loan.getLoanId());
        }
    }

    @Transactional(readOnly = true)
    public Map<String, Object> matchBank(String productType, Long productId, Long paymentTypeId) {
        if (productId == null) {
            return Map.of();
        }
        try {
            GLAccount fundSource = null;
            if ("loan".equals(productType)) {
                fundSource = accountingProcessorHelper.getLinkedGLAccountForLoanProduct(productId,
                        CashAccountsForLoan.FUND_SOURCE.getValue(), paymentTypeId);
            } else if ("savings".equals(productType)) {
                fundSource = accountingProcessorHelper.getLinkedGLAccountForSavingsProduct(productId,
                        CashAccountsForSavings.SAVINGS_REFERENCE.getValue(), paymentTypeId);
            }
            TreasuryBankAccount bank = bankFor(fundSource);
            if (bank == null) {
                return Map.of();
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("id", bank.getId());
            data.put("name", bank.getName());
            data.put("currencyCode", bank.getCurrencyCode());
            data.put("glAccountId", bank.getGlAccount() == null ? null : bank.getGlAccount().getId());
            return data;
        } catch (RuntimeException ex) {
            return Map.of();
        }
    }

    private TreasuryBankAccount bankFor(GLAccount fundSource) {
        if (fundSource == null || fundSource.getId() == null) {
            return null;
        }
        return bankAccountRepository.findByGlAccountId(fundSource.getId()).filter(TreasuryBankAccount::isActive).orElse(null);
    }
}
