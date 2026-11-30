/**
 * Licensed to the Apache Software Foundation (ASF) under one or more contributor license agreements.
 * See the NOTICE file distributed with this work for additional information regarding copyright ownership.
 * The ASF licenses this file to you under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the License is
 * distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
 */
package org.apache.fineract.portfolio.loanaccount.balloon;

import static org.apache.fineract.portfolio.loanaccount.domain.balloon.BalloonComponents.rule;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.accounting.glaccount.domain.GLAccount;
import org.apache.fineract.accounting.glaccount.domain.GLAccountRepository;
import org.apache.fineract.infrastructure.core.serialization.gson.LocalDateAdapter;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.datascope.DataScopeService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.delinquency.helper.DelinquencyEffectivePauseHelper;
import org.apache.fineract.portfolio.delinquency.service.DelinquencyReadPlatformService;
import org.apache.fineract.portfolio.delinquency.service.DelinquencyWritePlatformServiceHelper;
import org.apache.fineract.portfolio.delinquency.service.LoanDelinquencyDomainService;
import org.apache.fineract.portfolio.loanaccount.balloon.repository.BalloonProductConfigurationRepository;
import org.apache.fineract.portfolio.loanaccount.data.CollectionData;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepository;
import org.apache.fineract.portfolio.loanaccount.domain.balloon.BalloonChargeHandling;
import org.apache.fineract.portfolio.loanaccount.domain.balloon.BalloonComponents;
import org.apache.fineract.portfolio.loanaccount.domain.balloon.BalloonScheduleTransformation;
import org.apache.fineract.portfolio.loanaccount.domain.balloon.LoanBalloonOperation;
import org.apache.fineract.portfolio.loanaccount.domain.balloon.LoanBalloonOperationRepository;
import org.apache.fineract.portfolio.loanaccount.domain.transactionprocessor.impl.CredesalAccruedInterestLoanRepaymentScheduleTransactionProcessor;
import org.apache.fineract.portfolio.loanaccount.domain.transactionprocessor.impl.CredesalPenaltiesFeesInterestPrincipalLoanRepaymentScheduleTransactionProcessor;
import org.apache.fineract.portfolio.loanaccount.exception.LoanNotFoundException;
import org.apache.fineract.portfolio.loanaccount.service.LoanBalanceService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class LoanBalloonService {

    public static final Gson JSON = new GsonBuilder().registerTypeAdapter(LocalDate.class, new LocalDateAdapter().nullSafe()).create();
    private final LoanRepository loans;
    private final LoanBalloonOperationRepository operations;
    private final BalloonProductConfigurationRepository configurations;
    private final GLAccountRepository accounts;
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;

    private final PlatformSecurityContext security;
    private final DataScopeService scope;
    private final LoanBalanceService balances;
    private final org.apache.fineract.portfolio.loanaccount.service.LoanArrearsAgingService arrears;
    private final LoanDelinquencyDomainService delinquency;
    private final DelinquencyReadPlatformService delinquencyRead;
    private final DelinquencyEffectivePauseHelper pauses;
    private final DelinquencyWritePlatformServiceHelper classification;
    private final LoanBalloonAccounting accounting;

    public record Request(String name, String reason, String repaymentSource, LocalDate dueDate, BalloonComponents components,
            String quoteHash) {
    }

    public record Validation(String quoteHash, String idempotencyKey) {
    }

    public record Configuration(Long receivableAccountId, int maximumExtensionDays, boolean enabled, Long version) {
    }

    public record PaymentRequest(LocalDate transactionDate, BigDecimal amount) {
    }

    @Transactional(readOnly = true)
    public Map<String, Object> read(Long loanId) {
        security.authenticatedUser().validateHasReadPermission("LOAN");
        Loan loan = loan(loanId, false);
        var result = identity(loan);
        var config = configurations.findByProductId(loan.productId()).orElse(null);
        result.put("configuration", config == null ? Map.of("enabled", false) : configView(config));
        result.put("operations", operations.findByLoan_IdOrderByIdDesc(loanId).stream().map(this::view).toList());
        result.put("schedule", scheduleView(loan));
        result.put("availableOverdue", available(loan));
        result.put("businessDate", DateUtils.getBusinessLocalDate());
        List<String> blockers = new ArrayList<>();
        try {
            eligible(loan, config);
        } catch (org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException e) {
            blockers.add(e.getMessage());
        }
        result.put("blockers", blockers);
        result.put("canPrepare", security.authenticatedUser().hasAnyPermission("ALL_FUNCTIONS", "CREATE_LOAN_BALLOON"));
        result.put("canValidate", security.authenticatedUser().hasAnyPermission("ALL_FUNCTIONS", "VALIDATE_LOAN_BALLOON"));
        return result;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> quote(Long loanId, Request request) {
        security.authenticatedUser().validateHasPermissionTo("CREATE_LOAN_BALLOON");
        return quote(loan(loanId, false), request);
    }

    private Map<String, Object> quote(Loan loan, Request request) {
        var config = configuration(loan);
        eligible(loan, config);
        if (request == null || request.components() == null || request.dueDate() == null) {
            throw rule("request.required", "Select components and a balloon due date");
        }
        var plan = BalloonScheduleTransformation.quote(loan.getRepaymentScheduleInstallments(), loan.getCurrency(),
                DateUtils.getBusinessLocalDate(), request.dueDate(), config.getMaximumExtensionDays(), request.components());
        var chargePortions = BalloonChargeHandling.quote(loan, plan);
        var before = metrics(loan);
        var proposed = copies(loan);
        var previewLoan = loan.balloonSchedulePreview(proposed);
        BalloonScheduleTransformation.apply(previewLoan, proposed, loan.getCurrency(), -1L, plan);
        var after = metrics(previewLoan);
        var result = identity(loan);
        result.put("plan", plan);
        result.put("chargePortions", chargePortions);
        result.put("before", before);
        result.put("after", after);
        result.put("daysReduced", before.getDelinquentDays() - after.getDelinquentDays());
        result.put("categoryBefore", category(loan, before.getDelinquentDays()));
        result.put("categoryAfter", category(loan, after.getDelinquentDays()));
        result.put("installmentsFullyCleared", plan.allocations().stream().filter(
                a -> BalloonScheduleTransformation.source(proposed, a.installment()).getTotalOutstanding(loan.getCurrency()).isZero())
                .count());
        result.put("remainingOverdue", after.getDelinquentAmount());
        result.put("schedule", scheduleView(previewLoan));
        result.put("oldMaturity", loan.getMaturityDate());
        result.put("newMaturity", plan.dueDate());
        result.put("interestRate", BigDecimal.ZERO);
        result.put("moraRate", BigDecimal.ZERO);
        result.put("cashReceived", BigDecimal.ZERO);
        BigDecimal beforeDebt = recognizedDebt(loan);
        BigDecimal afterDebt = recognizedDebt(previewLoan);
        if (beforeDebt.compareTo(afterDebt) != 0) {
            throw rule("debt.not.conserved", "Native recognized debt is not conserved by this proposal");
        }
        result.put("recognizedDebtBefore", beforeDebt);
        result.put("recognizedDebtAfter", afterDebt);
        result.put("journal", accounting.preview(loan, config.getReceivableAccountId(), plan.components()));
        result.put("configuration", configView(config));
        result.put("quoteHash", fingerprint(loan, request, config, plan, chargePortions));
        return result;
    }

    @Transactional
    public Map<String, Object> submit(Long loanId, Request request) {
        security.authenticatedUser().validateHasPermissionTo("CREATE_LOAN_BALLOON");
        Loan loan = loan(loanId, true);
        if (request == null) {
            throw rule("request.required", "A proposal is required");
        }
        requiredText(request.name(), 100, "name");
        requiredText(request.reason(), 1000, "reason");
        requiredText(request.repaymentSource(), 1000, "repaymentSource");
        var quote = quote(loan, request);
        if (!Objects.equals(request.quoteHash(), quote.get("quoteHash"))) {
            throw rule("stale.quote", "Refresh and review the latest quote");
        }
        var event = new LoanBalloonOperation();
        event.setLoan(loan);
        event.setName(request.name().trim());
        event.setReason(request.reason().trim());
        event.setRepaymentSource(request.repaymentSource().trim());
        event.setPreparedBy(security.authenticatedUser().getId());
        event.setStatus("SUBMITTED");
        event.setPlan((BalloonScheduleTransformation.Plan) quote.get("plan"));
        event.setChargePortions(BalloonChargeHandling.quote(loan, event.plan()));
        event.setReceivableAccountId(configuration(loan).getReceivableAccountId());
        event.setSourceAccounts(accounting.sourceAccounts(loan));
        event.setQuoteHash(request.quoteHash());
        event.setReviewJson(JSON.toJson(quote));
        event.setBeforeMaturity(loan.getMaturityDate());
        operations.saveAndFlush(event);
        return view(event);
    }

    @Transactional
    public Map<String, Object> validate(Long loanId, Long operationId, Validation command) {
        security.authenticatedUser().validateHasPermissionTo("VALIDATE_LOAN_BALLOON");
        Loan loan = loan(loanId, true);
        var event = operation(loanId, operationId);
        if (command == null || command.idempotencyKey() == null || command.idempotencyKey().isBlank()
                || command.idempotencyKey().length() > 100) {
            throw rule("idempotency.required", "Provide an idempotency key of at most 100 characters");
        }
        if (event.isExecuted() && command.idempotencyKey().equals(event.getIdempotencyKey())
                && Objects.equals(command.quoteHash(), event.getQuoteHash())) {
            return view(event);
        }
        if (!"SUBMITTED".equals(event.getStatus())) {
            throw rule("not.submitted", "Only a submitted proposal can be validated");
        }
        if (operations.findByIdempotencyKey(command.idempotencyKey()).isPresent()) {
            throw rule("idempotency.conflict", "This execution key has already been used");
        }
        Request request = new Request(event.getName(), event.getReason(), event.getRepaymentSource(), event.getDueDate(),
                event.plan().components(), event.getQuoteHash());
        var refreshed = quote(loan, request);
        if (!Objects.equals(event.getQuoteHash(), command.quoteHash())
                || !Objects.equals(event.getQuoteHash(), refreshed.get("quoteHash"))) {
            throw rule("stale.quote", "Financial state or settings changed; prepare and review a new proposal");
        }
        // Same-day posted accrual needs explicit native reconciliation, never silent erasure.
        if (loan.getLoanTransactions().stream()
                .anyMatch(t -> t.isNotReversed() && t.isAccrual() && !t.getTransactionDate().isBefore(event.getEffectiveDate()))) {
            throw rule("effective.date.accrual.requires.reconciliation",
                    "Reconcile already-posted effective-date accrual before applying this proposal");
        }
        event.setAfterTransactionId(
                loan.getLoanTransactions().stream().map(t -> t.getId()).filter(Objects::nonNull).max(Long::compareTo).orElse(null));
        event.setValidatedBy(security.authenticatedUser().getId());
        event.setIdempotencyKey(command.idempotencyKey());
        BalloonScheduleTransformation.apply(loan, loan.getRepaymentScheduleInstallments(), loan.getCurrency(), event.getId(), event.plan());
        BalloonChargeHandling.defer(event);
        event.setStatus("EXECUTED");
        loan.updateBalloonMaturity(event.getDueDate());
        balances.updateLoanSummaryDerivedFields(loan);
        arrears.updateLoanArrearsAgeingDetails(loan);
        var metrics = metrics(loan);
        classification.applyDelinquencyForLoan(loan, loan.getLoanProduct().getDelinquencyBucket(), metrics.getDelinquentDays());
        accounting.create(event);
        // A same-maturity relocation can conserve every parent balance. Still invalidate concurrent old-state writes.
        entityManager.lock(loan, jakarta.persistence.LockModeType.OPTIMISTIC_FORCE_INCREMENT);
        operations.saveAndFlush(event);
        loans.saveAndFlush(loan);
        return view(event);
    }

    @Transactional
    public Map<String, Object> cancel(Long loanId, Long operationId, boolean reject) {
        security.authenticatedUser().validateHasPermissionTo(reject ? "VALIDATE_LOAN_BALLOON" : "CREATE_LOAN_BALLOON");
        loan(loanId, true);
        var event = operation(loanId, operationId);
        if (!"SUBMITTED".equals(event.getStatus())) {
            throw rule("cannot.cancel.executed", "Only an unexecuted proposal can be cancelled or rejected");
        }
        if (!reject && !Objects.equals(event.getPreparedBy(), security.authenticatedUser().getId())) {
            throw rule("cancel.not.owner", "Only its preparer can cancel this proposal");
        }
        event.setStatus(reject ? "REJECTED" : "CANCELLED");
        operations.saveAndFlush(event);
        return view(event);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> paymentPreview(Long loanId, Long operationId, PaymentRequest request) {
        security.authenticatedUser().validateHasPermissionTo("REPAYMENT_LOAN");
        Loan loan = loan(loanId, false);
        var event = operation(loanId, operationId);
        if (!event.isExecuted()) {
            throw rule("payment.not.executed", "The selected balloon is not active");
        }
        if (request == null || request.amount() == null || request.amount().signum() <= 0
                || !Objects.equals(request.transactionDate(), DateUtils.getBusinessLocalDate())) {
            throw rule("payment.preview.current.date", "Select a positive amount and the current business date for a balloon payment");
        }
        try {
            request.amount().setScale(loan.getCurrency().getDigitsAfterDecimal(), java.math.RoundingMode.UNNECESSARY);
        } catch (ArithmeticException invalid) {
            throw rule("currency.precision", "Payment must use the loan currency precision", invalid);
        }
        var proposed = copies(loan);
        var preview = loan.balloonSchedulePreview(proposed);
        var transaction = org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction.loanPayment(preview, loan.getOffice(),
                org.apache.fineract.organisation.monetary.domain.Money.of(loan.getCurrency(), request.amount()), null,
                request.transactionDate(), org.apache.fineract.infrastructure.core.domain.ExternalId.empty(),
                org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionType.REPAYMENT);
        transaction.setBalloonPaymentOperationId(operationId);
        org.apache.fineract.portfolio.loanaccount.domain.balloon.BalloonPaymentAllocation.allocate(transaction, loan.getCurrency(),
                proposed);
        var result = identity(loan);
        result.put("before", metrics(loan));
        result.put("after", metrics(preview));
        result.put("components", new BalloonComponents(transaction.getPrincipalPortion(), transaction.getInterestPortion(),
                transaction.getFeeChargesPortion(), transaction.getPenaltyChargesPortion()));
        result.put("outstanding", proposed.stream().filter(p -> operationId.equals(p.getBalloonOperationId()))
                .map(p -> BalloonComponents.outstanding(p, loan.getCurrency())).findFirst().orElseThrow());
        result.put("balloonId", operationId);
        result.put("receivableAccountId", event.getReceivableAccountId());
        result.put("quoteHash", org.apache.fineract.portfolio.loanaccount.domain.balloon.BalloonPaymentQuote.fingerprint(loan, operationId,
                request.transactionDate(), request.amount()));
        return result;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> readClient(Long clientId) {
        security.authenticatedUser().validateHasReadPermission("CLIENT");
        security.authenticatedUser().validateHasReadPermission("LOAN");
        var visible = new ArrayList<Map<String, Object>>();
        String name = "";
        for (var event : operations.findByLoan_Client_IdOrderByIdDesc(clientId)) {
            try {
                var loan = loan(event.getLoan().getId(), false);
                name = loan.getClient().getDisplayName();
                visible.add(view(event));
            } catch (LoanNotFoundException hidden) { /*
                                                      * Inaccessible loans do not appear in client summaries or exports.
                                                      */ }
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("clientId", clientId);
        result.put("clientName", name);
        result.put("operations", visible);
        result.put("currency", "");
        result.put("currentUserId", security.authenticatedUser().getId());
        result.put("canPrepare", false);
        result.put("canValidate", security.authenticatedUser().hasAnyPermission("ALL_FUNCTIONS", "VALIDATE_LOAN_BALLOON"));
        return result;
    }

    @Transactional
    public Map<String, Object> reverse(Long loanId, Long operationId, String reason) {
        security.authenticatedUser().validateHasPermissionTo("ADJUST_LOAN");
        requiredText(reason, 1000, "reason");
        Loan loan = loan(loanId, true);
        var event = operation(loanId, operationId);
        if ("REVERSED".equals(event.getStatus())) {
            return view(event);
        }
        if (!event.isExecuted()) {
            throw rule("reversal.not.executed", "Only an executed balloon can be reversed");
        }
        if (!reversalBlockers(event).isEmpty()) {
            throw rule("reversal.dependencies", String.join("; ", reversalBlockers(event)));
        }
        for (var allocation : event.plan().allocations()) {
            var period = BalloonScheduleTransformation.source(loan.getRepaymentScheduleInstallments(), allocation.installment());
            allocation.before().restore(period);
            period.setBalloonRestructured(
                    loan.getBalloonOperations().stream().anyMatch(e -> e.isExecuted() && !e.getId().equals(event.getId())
                            && e.plan().allocations().stream().anyMatch(a2 -> a2.installment() == allocation.installment())));
        }
        for (var portion : event.chargePortions()) {
            var charge = loan.getCharges().stream().filter(c -> c.getId().equals(portion.chargeId())).findFirst().orElseThrow();
            charge.releaseBalloonPortion(org.apache.fineract.organisation.monetary.domain.Money.of(loan.getCurrency(), portion.amount()),
                    portion.installmentNumber());
        }
        loan.getRepaymentScheduleInstallments().removeIf(p -> event.getId().equals(p.getBalloonOperationId()));
        loan.updateBalloonMaturity(event.getBeforeMaturity());
        event.setStatus("REVERSED");
        event.setReversalReason(reason.trim());
        balances.updateLoanSummaryDerivedFields(loan);
        arrears.updateLoanArrearsAgeingDetails(loan);
        classification.applyDelinquencyForLoan(loan, loan.getLoanProduct().getDelinquencyBucket(), metrics(loan).getDelinquentDays());
        accounting.reverse(event);
        entityManager.lock(loan, jakarta.persistence.LockModeType.OPTIMISTIC_FORCE_INCREMENT);
        operations.saveAndFlush(event);
        loans.saveAndFlush(loan);
        return view(event);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> productConfiguration(Long productId) {
        security.authenticatedUser().validateHasReadPermission("LOANPRODUCT");
        return configurations.findByProductId(productId).map(this::configView).orElse(Map.of("enabled", false));
    }

    @Transactional
    public Map<String, Object> configure(Long productId, Configuration command) {
        security.authenticatedUser().validateHasPermissionTo("UPDATE_LOANPRODUCT");
        if (command == null || command.maximumExtensionDays() <= 0) {
            throw rule("extension.limit.required", "Configure a positive maximum extension in days");
        }
        GLAccount account = account(command.receivableAccountId());
        var config = configurations.findByProductId(productId).orElseGet(BalloonProductConfiguration::new);
        if (config.getId() != null && !Objects.equals(command.version(), config.getVersion())) {
            throw rule("configuration.stale", "The product configuration changed; refresh it");
        }
        config.setProductId(productId);
        config.setReceivableAccountId(account.getId());
        config.setMaximumExtensionDays(command.maximumExtensionDays());
        config.setEnabled(command.enabled());
        configurations.saveAndFlush(config);
        return configView(config);
    }

    public Loan loan(Long id, boolean lock) {
        Loan loan = lock
                ? loans.findAllByIdForRefinancingUpdate(List.of(id)).stream().findFirst().orElseThrow(() -> new LoanNotFoundException(id))
                : loans.findById(id).orElseThrow(() -> new LoanNotFoundException(id));
        var client = loan.getClient();
        if (client == null
                || !scope.canAccessLoan(loan.getId(), loan.getClientId(), client.getOffice().getId(), null,
                        loan.getLoanOfficer() == null ? null : loan.getLoanOfficer().getId(), client.staffId(), client.gestorId())
                || loan.isRestricted() && !scope.canReadRestrictedLoans()) {
            throw new LoanNotFoundException(id);
        }
        return loan;
    }

    public LoanBalloonOperation operation(Long loanId, Long id) {
        return operations.findById(id).filter(e -> Objects.equals(e.getLoan().getId(), loanId))
                .orElseThrow(() -> new LoanNotFoundException(loanId));
    }

    private BalloonProductConfiguration configuration(Loan loan) {
        return configurations.findByProductId(loan.productId()).orElseThrow(
                () -> rule("product.not.configured", "Configure balloon CxC accounting and maximum extension on this product"));
    }

    private void eligible(Loan loan, BalloonProductConfiguration config) {
        if (config == null || !config.isEnabled() || config.getMaximumExtensionDays() <= 0) {
            throw rule("product.not.enabled", "Balloon restructuring is not configured and enabled on this product");
        }
        account(config.getReceivableAccountId());
        if (!loan.getStatus().isActive() || loan.isBlocked() || loan.isFrozen() || loan.isMultiDisburmentLoan() || loan.isChargedOff()
                || loan.isInterestBearingAndInterestRecalculationEnabled() || loan.isProgressiveSchedule()) {
            throw rule("unsupported.loan", "This loan state or schedule is not supported for balloon restructuring");
        }
        var terms = loan.getLoanProductRelatedDetail();
        if (terms.getAnnualNominalInterestRate() != null && terms.getAnnualNominalInterestRate().signum() > 0
                && (!terms.getInterestMethod().isDecliningBalance() || terms
                        .getInterestCalculationPeriodMethod() != org.apache.fineract.portfolio.loanproduct.domain.InterestCalculationPeriodMethod.DAILY)) {
            throw rule("unsupported.interest", "Initial balloon support requires daily declining-balance interest or a zero-interest loan");
        }
        if (!loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()) {
            throw rule("unsupported.accounting", "Initial balloon support requires periodic accrual accounting");
        }
        String strategy = loan.getTransactionProcessingStrategyCode();
        if (!CredesalPenaltiesFeesInterestPrincipalLoanRepaymentScheduleTransactionProcessor.STRATEGY_CODE.equals(strategy)
                && !CredesalAccruedInterestLoanRepaymentScheduleTransactionProcessor.STRATEGY_CODE.equals(strategy)) {
            throw rule("unsupported.strategy", "Use a supported CREDESAL repayment strategy");
        }
        if (loan.getLoanProduct().getDelinquencyBucket() == null) {
            throw rule("classification.required", "Configure a delinquency bucket on the loan product");
        }
        if (loan.getRepaymentScheduleInstallments().stream()
                .anyMatch(p -> p.getBalloonOperationId() != null && p.getTotalOutstanding(loan.getCurrency()).isGreaterThanZero())) {
            throw rule("outstanding.balloon.exists", "Resolve the outstanding balloon before creating another");
        }
    }

    private GLAccount account(Long id) {
        GLAccount account = id == null ? null : accounts.findById(id).orElse(null);
        if (account == null || account.isDisabled() || account.isHeaderAccount() || !Integer.valueOf(1).equals(account.getType())) {
            throw rule("invalid.receivable.account", "Balloon CxC requires an active detail-level asset GL account");
        }
        return account;
    }

    private Map<String, Object> configView(BalloonProductConfiguration config) {
        GLAccount account = accounts.findById(config.getReceivableAccountId()).orElse(null);
        var result = new LinkedHashMap<String, Object>();
        result.put("enabled", config.isEnabled());
        result.put("version", config.getVersion());
        result.put("maximumExtensionDays", config.getMaximumExtensionDays());
        result.put("receivableAccountId", config.getReceivableAccountId());
        result.put("accountName", account == null ? "" : account.getName());
        result.put("accountCode", account == null ? "" : account.getGlCode());
        return result;
    }

    private CollectionData metrics(Loan loan) {
        return delinquency.getOverdueCollectionData(loan,
                pauses.calculateEffectiveDelinquencyList(delinquencyRead.retrieveLoanDelinquencyActions(loan.getId())));
    }

    private String category(Loan loan, long days) {
        return loan.getLoanProduct().getDelinquencyBucket().getRanges().stream()
                .filter(r -> r.getMinimumAgeDays() <= days && (r.getMaximumAgeDays() == null || r.getMaximumAgeDays() >= days))
                .map(r -> r.getClassification()).findFirst().orElse("UNCLASSIFIED");
    }

    private List<String> reversalBlockers(LoanBalloonOperation event) {
        if (!event.isExecuted()) {
            return List.of("Only an executed balloon can be reversed");
        }
        var loan = event.getLoan();
        boolean later = loan.getLoanTransactions().stream().anyMatch(t -> t.isNotReversed() && t.getId() != null
                && (event.getAfterTransactionId() == null || t.getId() > event.getAfterTransactionId()));
        boolean laterBalloon = loan.getBalloonOperations().stream().anyMatch(e -> e.isExecuted() && e.getId() > event.getId());
        return later || laterBalloon ? List.of("Resolve later payments, accruals or restructuring events before reversing this balloon")
                : List.of();
    }

    private Map<String, Object> view(LoanBalloonOperation e) {
        var r = new LinkedHashMap<String, Object>();
        r.put("loanId", e.getLoan().getId());
        r.put("accountNo", e.getLoan().getAccountNumber());
        r.put("currency", e.getLoan().getCurrencyCode());
        r.put("review", JSON.fromJson(e.getReviewJson(), Object.class));
        r.put("canReverse", security.authenticatedUser().hasAnyPermission("ALL_FUNCTIONS", "ADJUST_LOAN") && e.isExecuted());
        r.put("reversalBlockers", reversalBlockers(e));
        r.put("reversalReason", e.getReversalReason());
        r.put("id", e.getId());
        r.put("version", e.getVersion());
        r.put("status", e.getStatus());
        r.put("name", e.getName());
        r.put("reason", e.getReason());
        r.put("repaymentSource", e.getRepaymentSource());
        r.put("preparedBy", e.getPreparedBy());
        r.put("validatedBy", e.getValidatedBy());
        r.put("effectiveDate", e.getEffectiveDate());
        r.put("dueDate", e.getDueDate());
        r.put("components", e.plan().components());
        r.put("allocations", e.plan().allocations());
        r.put("quoteHash", e.getQuoteHash());
        r.put("journalTransactionId", e.getJournalTransactionId());
        r.put("repayments", e.getLoan().getLoanTransactions().stream().filter(t -> t.isRepayment() && t.isNotReversed())
                .flatMap(t -> t.getLoanTransactionToRepaymentScheduleMappings().stream()
                        .filter(m -> e.getId().equals(m.getLoanRepaymentScheduleInstallment().getBalloonOperationId()))
                        .map(m -> Map.of("transactionId", t.getId(), "date", t.getTransactionDate(), "components", new BalloonComponents(
                                m.getPrincipalPortion(), m.getInterestPortion(), m.getFeeChargesPortion(), m.getPenaltyChargesPortion()))))
                .toList());
        r.put("outstanding",
                e.getLoan().getRepaymentScheduleInstallments().stream().filter(p -> Objects.equals(e.getId(), p.getBalloonOperationId()))
                        .map(p -> BalloonComponents.outstanding(p, e.getLoan().getCurrency())).findFirst().orElse(BalloonComponents.ZERO));
        return r;
    }

    private Map<String, Object> identity(Loan loan) {
        var r = new LinkedHashMap<String, Object>();
        r.put("loanId", loan.getId());
        r.put("loanVersion", loan.getVersion());
        r.put("accountNo", loan.getAccountNumber());
        r.put("clientId", loan.getClientId());
        r.put("clientName", loan.getClient().getDisplayName());
        r.put("currency", loan.getCurrencyCode());
        r.put("productId", loan.productId());
        r.put("maturity", loan.getMaturityDate());
        r.put("officeId", loan.getOfficeId());
        r.put("currentUserId", security.authenticatedUser().getId());
        return r;
    }

    private BalloonComponents available(Loan loan) {
        return loan.getRepaymentScheduleInstallments().stream()
                .filter(p -> p.getBalloonOperationId() == null && p.getDueDate().isBefore(DateUtils.getBusinessLocalDate()))
                .map(p -> BalloonComponents.recognizedOutstanding(p, loan.getCurrency()))
                .reduce(BalloonComponents.ZERO, BalloonComponents::add);
    }

    private BigDecimal recognizedDebt(Loan loan) {
        return loan.getRepaymentScheduleInstallments().stream()
                .map(p -> BalloonComponents.recognizedOutstanding(p, loan.getCurrency()).total()).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private List<Map<String, Object>> scheduleView(Loan loan) {
        return loan.getRepaymentScheduleInstallments().stream().sorted(Comparator.comparing(LoanRepaymentScheduleInstallment::getDueDate)
                .thenComparing(LoanRepaymentScheduleInstallment::getInstallmentNumber)).map(p -> {
                    var r = new LinkedHashMap<String, Object>();
                    r.put("installment", p.getInstallmentNumber());
                    r.put("dueDate", p.getDueDate());
                    r.put("charged", BalloonComponents.charged(p));
                    r.put("outstanding", BalloonComponents.outstanding(p, loan.getCurrency()));
                    r.put("balloonId", p.getBalloonOperationId());
                    r.put("restructured", p.isBalloonRestructured());
                    return (Map<String, Object>) r;
                }).toList();
    }

    private List<LoanRepaymentScheduleInstallment> copies(Loan loan) {
        List<LoanRepaymentScheduleInstallment> copies = new ArrayList<>();
        for (var p : loan.getRepaymentScheduleInstallments()) {
            var c = new LoanRepaymentScheduleInstallment(loan, p.getInstallmentNumber(), p.getFromDate(), p.getDueDate(), p.getPrincipal(),
                    p.getInterestCharged(), p.getFeeChargesCharged(), p.getPenaltyCharges(), p.isRecalculatedInterestComponent(), null,
                    p.getRescheduleInterestPortion());
            BalloonScheduleTransformation.Snapshot.capture(p).restore(c);
            c.setPrincipalCompleted(p.getPrincipalCompleted());
            c.setPrincipalWrittenOff(p.getPrincipalWrittenOff());
            c.setInterestPaid(p.getInterestPaid());
            c.setInterestWaived(p.getInterestWaived());
            c.setInterestWrittenOff(p.getInterestWrittenOff());
            c.setFeeChargesPaid(p.getFeeChargesPaid());
            c.setFeeChargesWaived(p.getFeeChargesWaived());
            c.setFeeChargesWrittenOff(p.getFeeChargesWrittenOff());
            c.setPenaltyChargesPaid(p.getPenaltyChargesPaid());
            c.setPenaltyChargesWaived(p.getPenaltyChargesWaived());
            c.setPenaltyChargesWrittenOff(p.getPenaltyChargesWrittenOff());
            c.setAdditional(p.isAdditional());
            c.setMigrationMetricBaseline(p.isMigrationMetricBaseline());
            c.setBalloonOperationId(p.getBalloonOperationId());
            c.setBalloonEffectiveDate(p.getBalloonEffectiveDate());
            c.setBalloonRestructured(p.isBalloonRestructured());
            copies.add(c);
        }
        return copies;
    }

    private String fingerprint(Loan loan, Request request, BalloonProductConfiguration config, Object plan, Object charges) {
        var state = new LinkedHashMap<String, Object>();
        state.put("loanId", loan.getId());
        state.put("businessDate", DateUtils.getBusinessLocalDate());
        state.put("request",
                new Request(request.name() == null ? null : request.name().trim(),
                        request.reason() == null ? null : request.reason().trim(),
                        request.repaymentSource() == null ? null : request.repaymentSource().trim(), request.dueDate(),
                        request.components().atScale(loan.getCurrency().getDigitsAfterDecimal()), null));
        state.put("loanVersion", loan.getVersion());
        state.put("lastClosedBusinessDate", loan.getLastClosedBusinessDate());
        state.put("schedule", scheduleView(loan));
        state.put("plan", plan);
        state.put("charges", charges);
        state.put("configuration", configView(config));
        state.put("transactions",
                loan.getLoanTransactions().stream().map(
                        t -> List.of(t.getId() == null ? 0L : t.getId(), t.isReversed(), t.getTransactionDate(), t.getTypeOf().getValue()))
                        .toList());
        state.put("accounts", accounting.sourceAccounts(loan));
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.toJson(state).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void requiredText(String text, int maximum, String field) {
        if (text == null || text.isBlank() || text.length() > maximum) {
            throw rule("text.required", field + " is required and must respect its maximum length");
        }
    }
}
