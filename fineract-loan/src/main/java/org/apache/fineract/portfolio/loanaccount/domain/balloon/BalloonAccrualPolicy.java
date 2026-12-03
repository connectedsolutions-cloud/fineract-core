/**
 * Licensed to the Apache Software Foundation (ASF) under one or more contributor license agreements.
 * See the NOTICE file distributed with this work for additional information regarding copyright ownership.
 * The ASF licenses this file to you under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the License is
 * distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
 */
package org.apache.fineract.portfolio.loanaccount.domain.balloon;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.portfolio.loanaccount.domain.FinalLoanMetrics;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.transactionprocessor.PostDueAccruedInterestCalculator;
import org.apache.fineract.portfolio.loanaccount.domain.transactionprocessor.impl.CredesalAccruedInterestLoanRepaymentScheduleTransactionProcessor;
import org.apache.fineract.portfolio.loanproduct.domain.InterestCalculationPeriodMethod;

/** Contractual zero-accrual is component-specific; it never pauses whole-loan delinquency. */
public final class BalloonAccrualPolicy {

    private BalloonAccrualPolicy() {}

    /** Posting date alone does not identify the earning period: reconciled daily accrual ends at this boundary. */
    public static void validateEffectiveDateAccruals(Loan loan, LocalDate effectiveDate) {
        var boundaryTransactions = loan.getLoanTransactions().stream().filter(t -> t.isNotReversed()
                && (t.isAccrual() || t.isAccrualAdjustment() || t.isAccrualActivity()) && !t.getTransactionDate().isBefore(effectiveDate))
                .toList();
        if (boundaryTransactions.isEmpty()) {
            return;
        }
        var baseline = FinalLoanMetrics.baseline(loan);
        var terms = loan.getLoanProductRelatedDetail();
        boolean reconciledDailyBoundary = baseline != null && baseline.getMigrationInterestForecast() != null
                && baseline.getDueDate().isBefore(effectiveDate) && !loan.isProgressiveSchedule()
                && CredesalAccruedInterestLoanRepaymentScheduleTransactionProcessor.STRATEGY_CODE
                        .equals(loan.transactionProcessingStrategy())
                && terms.getInterestMethod().isDecliningBalance()
                && terms.getInterestCalculationPeriodMethod() == InterestCalculationPeriodMethod.DAILY;
        if (!reconciledDailyBoundary) {
            throw boundaryError();
        }
        var currency = loan.getCurrency();
        // Only already-earned, positive interest is covered by this adapter. Future postings and other components stay
        // blocked.
        if (boundaryTransactions.stream()
                .anyMatch(t -> !t.isAccrual() || !t.getTransactionDate().equals(effectiveDate)
                        || !t.getInterestPortion(currency).isGreaterThanZero() || !t.getPrincipalPortion(currency).isZero()
                        || !t.getFeeChargesPortion(currency).isZero() || !t.getPenaltyChargesPortion(currency).isZero()
                        || t.getAmount(currency).compareTo(t.getInterestPortion(currency)) != 0)) {
            throw boundaryError();
        }
        if (loan.getLoanTransactions().stream()
                .anyMatch(t -> t.isNotReversed() && t.isAccrualAdjustment() && t.getTransactionDate().isAfter(baseline.getDueDate()))) {
            throw boundaryError();
        }
        BigDecimal posted = loan.getLoanTransactions().stream()
                .filter(t -> t.isNotReversed() && t.isAccrual() && t.getTransactionDate().isAfter(baseline.getDueDate())
                        && !t.getTransactionDate().isAfter(effectiveDate))
                .map(t -> t.getInterestPortion(currency).getAmount()).reduce(BigDecimal.ZERO, BigDecimal::add);
        var expected = new PostDueAccruedInterestCalculator()
                .calculateAccruableThrough(loan, currency, loan.getRepaymentScheduleInstallments(), effectiveDate).getAmount();
        var carried = carriedMaterializedInterest(loan, currency).getAmount();
        // The native calculator integrates [source day, effective date), including actual principal repayments and
        // pauses.
        // Require both ledger recognition and materialized schedule counters to agree before preserving same-date
        // journals.
        if (posted.compareTo(expected) != 0 || baseline.getInterestAccrued(currency).getAmount().add(carried).compareTo(posted) != 0
                || Money.of(currency, baseline.getPostDueInterestCharged()).getAmount().add(carried).compareTo(posted) != 0) {
            throw boundaryError();
        }
    }

    private static GeneralPlatformDomainRuleException boundaryError() {
        return BalloonComponents.rule("effective.date.accrual.requires.reconciliation",
                "Posted accrual does not reconcile to the balloon effective-date boundary; review accruals before preparing this proposal");
    }

    public static List<LoanBalloonOperation> executed(Loan loan) {
        return loan == null || loan.getBalloonOperations() == null ? List.of()
                : loan.getBalloonOperations().stream().filter(LoanBalloonOperation::isExecuted).toList();
    }

    public static Money bearingPrincipal(Loan loan, MonetaryCurrency currency, Money totalPrincipal, LocalDate segmentStart) {
        BigDecimal excluded = BigDecimal.ZERO;
        for (var event : executed(loan)) {
            if (event.getEffectiveDate().isAfter(segmentStart)) {
                continue;
            }
            BigDecimal collected = loan.getLoanTransactions().stream()
                    .filter(t -> t.isNotReversed() && t.isRepaymentLikeType() && !t.getTransactionDate().isAfter(segmentStart))
                    .flatMap(t -> t.getLoanTransactionToRepaymentScheduleMappings().stream())
                    .filter(m -> event.getId().equals(m.getLoanRepaymentScheduleInstallment().getBalloonOperationId()))
                    .map(m -> m.getPrincipalPortion(currency).getAmount()).reduce(BigDecimal.ZERO, BigDecimal::add);
            excluded = excluded.add(event.plan().components().principal().subtract(collected).max(BigDecimal.ZERO));
        }
        return Money.of(currency, totalPrincipal.getAmount().subtract(excluded).max(BigDecimal.ZERO));
    }

    public static List<LocalDate> boundaries(Loan loan, LocalDate start, LocalDate end) {
        return executed(loan).stream().map(LoanBalloonOperation::getEffectiveDate).filter(d -> d.isAfter(start) && d.isBefore(end))
                .distinct().sorted().toList();
    }

    public static Money carriedMaterializedInterest(Loan loan, MonetaryCurrency currency) {
        BigDecimal amount = executed(loan).stream().flatMap(e -> e.plan().allocations().stream())
                .map(a -> a.moved().interest().min(a.before().postDueInterest() == null ? BigDecimal.ZERO : a.before().postDueInterest())
                        .min(a.before().interestAccrued() == null ? BigDecimal.ZERO : a.before().interestAccrued()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return Money.of(currency, amount);
    }
}
