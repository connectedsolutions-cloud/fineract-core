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
package org.apache.fineract.organisation.teller.service;

import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.portfolio.client.domain.Client;
import org.apache.fineract.portfolio.client.domain.ClientTransaction;
import org.apache.fineract.portfolio.paymentdetail.domain.PaymentDetail;
import org.apache.fineract.portfolio.paymentdetail.service.CashierRoutingContext;
import org.apache.fineract.portfolio.paymentdetail.service.PaymentDefaultsContext;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountTransaction;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Prospective custody of native savings-family/client transactions; no duplicate GL or manual teller row. */
@Service
@RequiredArgsConstructor
public class ProductCashierMovementService {

    private final EntityManager em;
    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final LoanCashierMovementService sessions;
    private final org.apache.fineract.portfolio.account.service.AccountAssociationsReadPlatformService associations;
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper accounting;
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private org.apache.fineract.portfolio.treasury.service.TreasuryProductLinkService treasury;

    public record BankRoute(Long paymentTypeId, Long bankAccountId, String bankName, String currencyCode) {
    }

    public record Options(List<LoanCashierMovementService.Session> sessions, List<LoanCashierMovementService.PaymentMethod> paymentMethods,
            Long requiredCashierId, BigDecimal activationAmount, String currencyCode, boolean internalFunding, String activationOperation,
            List<BankRoute> bankRoutes) {
    }

    private void scope(Office office) {
        if (!office.getHierarchy().startsWith(security.authenticatedUser().getOffice().getHierarchy()))
            throw rule("office.denied", "Account outside the confirming user's office scope");
    }

    @Transactional(readOnly = true)
    public Options options(Long accountId, Long clientId, String operation) {
        if ((accountId == null) == (clientId == null)) throw rule("account.required", "Specify one savings/deposit account or client");
        Office office;
        BigDecimal activation = BigDecimal.ZERO;
        String currency = null;
        boolean internal = false;
        String activationOperation = "DEPOSIT";
        if (accountId != null) {
            SavingsAccount account = em.find(SavingsAccount.class, accountId);
            if (account == null) throw new jakarta.ws.rs.NotFoundException();
            int type = account.depositAccountType().getValue();
            security.authenticatedUser().validateHasReadPermission(
                    type == 200 ? "FIXEDDEPOSITACCOUNT" : type == 300 ? "RECURRINGDEPOSITACCOUNT" : "SAVINGSACCOUNT");
            office = account.office();
            activation = account.activateWithBalance().getAmount();
            currency = account.getCurrency().getCode();
            if (type == 200) for (var charge : account.charges())
                if (charge.isSavingsActivation()) activation = activation.add(charge.getAmount(account.getCurrency()).getAmount());
            internal = account.getReinvestmentSourceAccountId() != null
                    || (type != 100 && associations.retriveSavingsLinkedAssociation(accountId) != null);
            activationOperation = account.getReinvestmentSourceAccountId() != null ? "REINVESTMENT"
                    : internal ? "INTERNAL_TRANSFER" : "DEPOSIT";
        } else {
            security.authenticatedUser().validateHasReadPermission("CLIENT");
            Client client = em.find(Client.class, clientId);
            if (client == null) throw new jakarta.ws.rs.NotFoundException();
            office = client.getOffice();
        }
        scope(office);
        var options = sessions.productOptions(office.getId());
        List<BankRoute> banks = new ArrayList<>();
        if (accountId != null && ("DEPOSIT".equals(operation) || "WITHDRAWAL".equals(operation))) {
            var account = em.find(SavingsAccount.class, accountId);
            if (account.savingsProduct().isCashBasedAccountingEnabled() || account.savingsProduct().isAccrualBasedAccountingEnabled())
                for (var method : options.paymentMethods()) {
                    var bank = treasury.resolveSavingsBank(account.productId(), method.id());
                    if (bank != null) banks.add(new BankRoute(method.id(), bank.getId(), bank.getName(), bank.getCurrencyCode()));
                }
        }
        return new Options(options.sessions(), options.paymentMethods(), null, activation, currency, internal, activationOperation, banks);
    }

    @Transactional
    public void savings(Map<String, Object> bridge) {
        if (PaymentDefaultsContext.isSuppressed()) return;
        em.flush();
        List<SavingsAccountTransaction> transactions = new ArrayList<>();
        for (Object item : (List<?>) bridge.getOrDefault("newSavingsTransactions", List.of())) {
            Number id = (Number) ((Map<?, ?>) item).get("id");
            if (id != null) transactions.add(em.find(SavingsAccountTransaction.class, id.longValue()));
        }
        transactions.removeIf(Objects::isNull);
        Map<Long, Boolean> previouslyEvaluated = new HashMap<>();
        Set<Long> touched = new LinkedHashSet<>();
        // Exclude uncommitted new rows from legacy creator inference before computing availability.
        for (var tx : transactions) {
            previouslyEvaluated.put(tx.getId(), tx.isCashierRoutingEvaluated());
            if (tx.isReversed())
                verifyCorrection("savings", tx.getId(), tx.getSavingsAccount().office(), touched);
            else if (!tx.isCashierRoutingEvaluated()) {
                tx.setCashierRoutingEvaluated(true);
                tx.setCashierId(null);
            }
        }
        em.flush();
        for (var tx : transactions) {
            if (tx.isReversed() || Boolean.TRUE.equals(previouslyEvaluated.get(tx.getId()))) continue;
            var account = tx.getSavingsAccount();
            scope(account.office());
            if (tx.isReversalTransaction()) continue;
            if (tx.isInternalSettlement() || Boolean.TRUE.equals(bridge.get("isAccountTransfer"))
                    || CashierRoutingContext.isInternalSettlement()) {
                tx.setInternalSettlement(true);
                if (tx.isDeposit() || tx.isWithdrawal()) {
                    resolveSource(tx);
                    tx.setFundingBankAccountId(null);
                    if (account.getReinvestmentSourceAccountId() != null) {
                        var sourceIds = jdbc.queryForList(
                                "SELECT funding_source_gl_account_id FROM m_savings_account_transaction WHERE savings_account_id=? AND transaction_type_enum=2 AND internal_settlement=TRUE AND is_reversed=FALSE AND funding_source_gl_account_id IS NOT NULL ORDER BY transaction_date DESC,id DESC LIMIT 1",
                                Long.class, account.getReinvestmentSourceAccountId());
                        if (!sourceIds.isEmpty()) tx.setFundingSourceGlAccountId(sourceIds.getFirst());
                    }
                }
                continue;
            }
            if (tx.getCashierOriginalTransactionId() != null) {
                copyCorrection(tx, touched);
                continue;
            }
            if (tx.isDeposit() || tx.isWithdrawal()) {
                resolveSource(tx);
                if (tx.getFundingBankAccountId() != null) {
                    if (CashierRoutingContext.requested() != null)
                        throw rule("source.conflict", "The configured bank payment cannot also select a cashier session");
                    continue;
                }
            }
            String direction = savingsDirection(tx.getTransactionType().name());
            if (direction != null && !tx.isDeposit() && !tx.isWithdrawal() && !custodyMethod(tx.getPaymentDetail())) continue;
            if (direction != null) capture("savings", tx.getId(), account.office(), account.getCurrency().getCode(), tx.getPaymentDetail(),
                    tx.getTransactionDate(), tx.getAmount(), direction, tx::setCashierId, touched);
        }
        em.flush();
        verifyBalances(touched, (String) bridge.get("currencyCode"));
    }

    /** Fees already captured at disbursal are accounting records, not another physical collection. */
    @Transactional
    public void client(Long transactionId) {
        if (PaymentDefaultsContext.isSuppressed()) return;
        ClientTransaction tx = em.find(ClientTransaction.class, transactionId);
        if (tx == null) throw rule("transaction.missing", "Client transaction is not persisted");
        scope(tx.getClient().getOffice());
        if (tx.isReversed()) {
            Set<Long> touched = new LinkedHashSet<>();
            verifyCorrection("client", tx.getId(), tx.getClient().getOffice(), touched);
            em.flush();
            verifyBalances(touched, tx.getCurrencyCode());
            return;
        }
        if (CashierRoutingContext.requested() != null)
            throw rule("fee.accounting.only", "Fees settled at disbursal do not collect money through a cashier again");
        // Existing prototype/history snapshots remain immutable; new accounting entries are explicitly unlinked.
        if (!tx.isCashierRoutingEvaluated()) {
            tx.setCashierRoutingEvaluated(true);
            tx.setCashierId(null);
        }
    }

    private void resolveSource(SavingsAccountTransaction tx) {
        var account = tx.getSavingsAccount();
        if (accounting == null
                || !(account.savingsProduct().isCashBasedAccountingEnabled() || account.savingsProduct().isAccrualBasedAccountingEnabled()))
            return;
        Long method = tx.getPaymentDetail() == null ? null : tx.getPaymentDetail().getPaymentType().getId();
        var source = accounting.getLinkedGLAccountForSavingsProduct(account.productId(),
                org.apache.fineract.accounting.common.AccountingConstants.CashAccountsForSavings.SAVINGS_REFERENCE.getValue(), method);
        tx.setFundingSourceGlAccountId(source.getId());
        var bank = treasury.resolveSavingsBank(account.productId(), method);
        if (bank != null) tx.setFundingBankAccountId(bank.getId());
    }

    private void capture(String source, Long id, Office office, String currency, PaymentDetail detail, LocalDate date, BigDecimal amount,
            String direction, java.util.function.Consumer<Long> assign, Set<Long> touched) {
        if (amount == null || amount.signum() < 0) throw rule("amount.invalid", "A valid cashier amount is required");
        if (amount.signum() == 0) return;
        var selection = sessions.prepareProduct(office.getId(), currency, detail, CashierRoutingContext.requested(), date,
                "OUT".equals(direction));
        if (selection == null || selection.session() == null) return;
        var owner = selection.session();
        assign.accept(owner.id());
        em.flush();
        jdbc.update("INSERT INTO m_" + source
                + "_cashier_movement(transaction_id,cashier_id,session_staff_id,confirmed_by_user_id,confirmed_by_staff_id,confirmed_by_other_operator,instrument,direction,amount,movement_date) VALUES(?,?,?,?,?,?,?,?,?,?)",
                id, owner.id(), owner.staffId(), selection.confirmedByUserId(), selection.confirmedByStaffId(), !owner.ownSession(),
                selection.instrument(), direction, amount, date);
        if ("CASH".equals(selection.instrument()) && "OUT".equals(direction)) touched.add(owner.id());
    }

    private void verifyCorrection(String source, Long id, Office office, Set<Long> touched) {
        scope(office);
        var links = jdbc
                .queryForList("SELECT cashier_id,instrument,direction FROM m_" + source + "_cashier_movement WHERE transaction_id=?", id);
        if (links.isEmpty()) {
            String table = "savings".equals(source) ? "m_savings_account_transaction" : "m_client_transaction";
            Integer legacy = jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " tx JOIN m_appuser actor ON actor.id=tx.created_by "
                    + "JOIN m_cashiers legacy_session ON (legacy_session.id=tx.cashier_id OR (tx.cashier_id IS NULL AND legacy_session.staff_id=actor.staff_id)) "
                    + "LEFT JOIN m_payment_detail pd ON pd.id=tx.payment_detail_id LEFT JOIN m_payment_type pt ON pt.id=pd.payment_type_id "
                    + "WHERE tx.id=? AND NOT tx.cashier_routing_evaluated AND (tx.payment_detail_id IS NULL OR pt.is_cash_payment=TRUE) "
                    + "AND tx.transaction_date>=legacy_session.start_date AND (legacy_session.end_date IS NULL OR tx.transaction_date<=legacy_session.end_date)",
                    Integer.class, id);
            if (legacy != null && legacy > 0) throw rule("correction.legacy",
                    "This historical transaction has inferred cashier custody; reconcile its original ownership before correcting it");
        }
        for (var link : links) {
            Long owner = ((Number) link.get("cashier_id")).longValue();
            sessions.lockProductSession(office.getId(), owner);
            if (CashierRoutingContext.requested() != null && !owner.equals(CashierRoutingContext.requested()))
                throw rule("correction.session", "Corrections must keep the original cashier session");
            if ("CASH".equals(link.get("instrument")) && "IN".equals(link.get("direction"))) touched.add(owner);
        }
    }

    private void copyCorrection(SavingsAccountTransaction replacement, Set<Long> touched) {
        Long originalId = replacement.getCashierOriginalTransactionId();
        var original = em.find(SavingsAccountTransaction.class, originalId);
        if (original == null || !original.getSavingsAccount().getId().equals(replacement.getSavingsAccount().getId()))
            throw rule("correction.origin", "Invalid cashier correction origin");
        replacement.setFundingSourceGlAccountId(original.getFundingSourceGlAccountId());
        replacement.setFundingBankAccountId(original.getFundingBankAccountId());
        replacement.setInternalSettlement(original.isInternalSettlement());
        if (original.getFundingBankAccountId() != null) {
            if (CashierRoutingContext.requested() != null)
                throw rule("source.conflict", "A bank correction must keep its original bank source");
            return;
        }
        var links = jdbc.queryForList("SELECT cashier_id,instrument,direction FROM m_savings_cashier_movement WHERE transaction_id=?",
                originalId);
        if (links.isEmpty()) {
            verifyCorrection("savings", originalId, replacement.getSavingsAccount().office(), touched);
            if (CashierRoutingContext.requested() != null)
                throw rule("correction.unlinked", "An unlinked transaction cannot acquire a cashier through correction");
            return;
        }
        verifyCorrection("savings", originalId, replacement.getSavingsAccount().office(), touched);
        var method = replacement.getPaymentDetail() == null ? null : replacement.getPaymentDetail().getPaymentType();
        String medium = method == null ? null
                : LoanCashierMovementService.instrument(Boolean.TRUE.equals(method.getIsCashPayment()), method.getCodeName(),
                        method.getName());
        if (!Objects.equals(medium, links.getFirst().get("instrument")))
            throw rule("correction.instrument", "Reverse the original movement before changing its cashier instrument");
        Long owner = ((Number) links.getFirst().get("cashier_id")).longValue();
        replacement.setCashierId(owner);
        em.flush();
        if ("CASH".equals(medium) && "OUT".equals(links.getFirst().get("direction"))) touched.add(owner);
        jdbc.update(
                "INSERT INTO m_savings_cashier_movement(transaction_id,cashier_id,session_staff_id,confirmed_by_user_id,confirmed_by_staff_id,confirmed_by_other_operator,instrument,direction,amount,movement_date,confirmed_at) SELECT ?,cashier_id,session_staff_id,confirmed_by_user_id,confirmed_by_staff_id,confirmed_by_other_operator,instrument,direction,?,movement_date,confirmed_at FROM m_savings_cashier_movement WHERE transaction_id=?",
                replacement.getId(), replacement.getAmount(), originalId);
    }

    private void verifyBalances(Set<Long> touched, String currency) {
        for (Long id : touched)
            if (sessions.availableCash(id, currency).signum() < 0)
                throw rule("cash.insufficient", "The selected cashier session has insufficient available cash");
    }

    private boolean custodyMethod(PaymentDetail detail) {
        if (detail == null || detail.getPaymentType() == null) return false;
        var method = detail.getPaymentType();
        return LoanCashierMovementService.instrument(Boolean.TRUE.equals(method.getIsCashPayment()), method.getCodeName(),
                method.getName()) != null;
    }

    static String savingsDirection(String operation) {
        return switch (operation) {
            case "DEPOSIT", "WITHDRAWAL_FEE", "ANNUAL_FEE", "PAY_CHARGE" -> "IN";
            case "WITHDRAWAL", "WAIVE_CHARGES", "INTEREST_POSTING", "OVERDRAFT_INTEREST" -> "OUT";
            default -> null;
        };
    }

    private static GeneralPlatformDomainRuleException rule(String code, String message) {
        return new GeneralPlatformDomainRuleException("error.msg.product.cashier." + code, message);
    }
}
