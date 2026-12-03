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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.portfolio.common.domain.DaysInYearType;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.apache.fineract.portfolio.loanaccount.domain.transactionprocessor.PostDueAccruedInterestCalculator;
import org.apache.fineract.portfolio.loanproduct.domain.InterestCalculationPeriodMethod;
import org.apache.fineract.portfolio.loanproduct.domain.InterestMethod;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProductRelatedDetail;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

class BalloonAccrualBoundaryTest {

    private final MonetaryCurrency currency = new MonetaryCurrency("USD", 2, 0);
    private final LocalDate sourceDay = LocalDate.of(2026, 11, 20);
    private final LocalDate effective = sourceDay.plusDays(4);
    private MockedStatic<MoneyHelper> money;
    private Loan loan;
    private LoanRepaymentScheduleInstallment anchor;
    private LoanTransaction current;
    private ArrayList<LoanTransaction> transactions;
    private ArrayList<LoanRepaymentScheduleInstallment> schedule;

    @BeforeEach
    void setup() {
        money = Mockito.mockStatic(MoneyHelper.class);
        money.when(MoneyHelper::getMathContext).thenReturn(new MathContext(19, RoundingMode.HALF_EVEN));
        money.when(MoneyHelper::getRoundingMode).thenReturn(RoundingMode.HALF_EVEN);
        loan = mock(Loan.class);
        when(loan.getCurrency()).thenReturn(currency);
        when(loan.transactionProcessingStrategy()).thenReturn("credesal-accrued-interest-first-strategy");
        var terms = mock(LoanProductRelatedDetail.class);
        when(loan.getLoanProductRelatedDetail()).thenReturn(terms);
        when(terms.getAnnualNominalInterestRate()).thenReturn(new BigDecimal("36.5"));
        when(terms.getInterestMethod()).thenReturn(InterestMethod.DECLINING_BALANCE);
        when(terms.getInterestCalculationPeriodMethod()).thenReturn(InterestCalculationPeriodMethod.DAILY);
        when(terms.fetchDaysInYearType()).thenReturn(DaysInYearType.DAYS_365);
        anchor = new LoanRepaymentScheduleInstallment(loan, 1, sourceDay.minusDays(1), sourceDay, new BigDecimal("1000"),
                new BigDecimal("14"), BigDecimal.ZERO, BigDecimal.ZERO, false, null, null);
        anchor.setAdditional(true);
        anchor.setMigrationMetricBaseline(true);
        anchor.setMigrationInterestForecast(BigDecimal.ZERO);
        anchor.setPostDueInterestCharged(new BigDecimal("4"));
        anchor.setInterestAccrued(new BigDecimal("4"));
        schedule = new ArrayList<>(List.of(anchor));
        when(loan.getRepaymentScheduleInstallments()).thenReturn(schedule);
        current = accrual(effective, "1");
        transactions = new ArrayList<>(List.of(accrual(effective.minusDays(1), "3"), current));
        when(loan.getLoanTransactions()).thenReturn(transactions);
    }

    @AfterEach
    void cleanup() {
        money.close();
    }

    @Test
    void sameDateRecognitionEndingAtEffectiveBoundaryIsPreservedWithoutMutation() {
        var before = BalloonScheduleTransformation.Snapshot.capture(anchor);
        BalloonAccrualPolicy.validateEffectiveDateAccruals(loan, effective);
        assertEquals(before, BalloonScheduleTransformation.Snapshot.capture(anchor));
        assertEquals(2, transactions.size());
    }

    @Test
    void preservedAccrualAndTransferredPrincipalProduceNoExtraInterestAfterBoundary() {
        BalloonAccrualPolicy.validateEffectiveDateAccruals(loan, effective);
        var plan = BalloonScheduleTransformation.quote(schedule, currency, effective, effective.plusMonths(1), 90,
                new BalloonComponents(new BigDecimal("1000"), new BigDecimal("14"), null, null));
        var event = new LoanBalloonOperation();
        event.setId(7L);
        event.setStatus("EXECUTED");
        event.setPlan(plan);
        when(loan.getBalloonOperations()).thenReturn(List.of(event));
        BalloonScheduleTransformation.apply(loan, schedule, currency, 7L, plan);
        assertEquals(0, new BigDecimal("4").compareTo(new PostDueAccruedInterestCalculator()
                .calculateAccruableThrough(loan, currency, schedule, effective.plusDays(2)).getAmount()));
        assertEquals(0, new PostDueAccruedInterestCalculator()
                .calculateUnmaterializedAccruableThrough(loan, currency, schedule, effective.plusDays(2)).getAmount().signum());
        assertEquals(2, transactions.size());
    }

    @Test
    void sameDateRepaymentDoesNotEraseInterestEarnedBeforeTheBoundary() {
        anchor.setPrincipalCompleted(new BigDecimal("100"));
        var repayment = mock(LoanTransaction.class);
        var principal = Money.of(currency, new BigDecimal("100"));
        when(repayment.isRepayment()).thenReturn(true);
        when(repayment.getTransactionDate()).thenReturn(effective);
        when(repayment.getPrincipalPortion(currency)).thenReturn(principal);
        transactions.add(repayment);
        BalloonAccrualPolicy.validateEffectiveDateAccruals(loan, effective);
        assertEquals(0, new BigDecimal("4").compareTo(
                new PostDueAccruedInterestCalculator().calculateAccruableThrough(loan, currency, schedule, effective).getAmount()));
    }

    @Test
    void futureAccrualStillRequiresReconciliation() {
        when(current.getTransactionDate()).thenReturn(effective.plusDays(1));
        assertThrows(RuntimeException.class, () -> BalloonAccrualPolicy.validateEffectiveDateAccruals(loan, effective));
    }

    @Test
    void unsupportedEarningConventionStillRequiresReconciliation() {
        when(loan.transactionProcessingStrategy()).thenReturn("credesal-penalties-fees-interest-principal-strategy");
        assertThrows(RuntimeException.class, () -> BalloonAccrualPolicy.validateEffectiveDateAccruals(loan, effective));
    }

    @Test
    void missingOpeningBoundaryStillRequiresReconciliation() {
        anchor.setMigrationMetricBaseline(false);
        assertThrows(RuntimeException.class, () -> BalloonAccrualPolicy.validateEffectiveDateAccruals(loan, effective));
    }

    @Test
    void feesAndAccrualAdjustmentsAreNotSilentlyAcceptedAsPriorDayInterest() {
        var fee = Money.of(currency, BigDecimal.ONE);
        var zero = Money.zero(currency);
        when(current.getFeeChargesPortion(currency)).thenReturn(fee);
        assertThrows(RuntimeException.class, () -> BalloonAccrualPolicy.validateEffectiveDateAccruals(loan, effective));
        when(current.getFeeChargesPortion(currency)).thenReturn(zero);
        var adjustment = mock(LoanTransaction.class);
        when(adjustment.isNotReversed()).thenReturn(true);
        when(adjustment.isAccrualAdjustment()).thenReturn(true);
        when(adjustment.getTransactionDate()).thenReturn(effective.minusDays(1));
        transactions.add(adjustment);
        assertThrows(RuntimeException.class, () -> BalloonAccrualPolicy.validateEffectiveDateAccruals(loan, effective));
    }

    @Test
    void extraPostedInterestOrUnreconciledScheduleCountersBlockBeforeMutation() {
        transactions.add(accrual(effective, "1"));
        assertThrows(RuntimeException.class, () -> BalloonAccrualPolicy.validateEffectiveDateAccruals(loan, effective));
        transactions.removeLast();
        anchor.setInterestAccrued(new BigDecimal("3"));
        assertThrows(RuntimeException.class, () -> BalloonAccrualPolicy.validateEffectiveDateAccruals(loan, effective));
        anchor.setInterestAccrued(new BigDecimal("4"));
        anchor.setPostDueInterestCharged(new BigDecimal("3"));
        assertThrows(RuntimeException.class, () -> BalloonAccrualPolicy.validateEffectiveDateAccruals(loan, effective));
    }

    @Test
    void reversedBoundaryPostingsDoNotBlock() {
        when(current.isNotReversed()).thenReturn(false);
        BalloonAccrualPolicy.validateEffectiveDateAccruals(loan, effective);
    }

    private LoanTransaction accrual(LocalDate date, String amount) {
        var result = mock(LoanTransaction.class);
        var value = Money.of(currency, new BigDecimal(amount));
        var zero = Money.zero(currency);
        when(result.isNotReversed()).thenReturn(true);
        when(result.isAccrual()).thenReturn(true);
        when(result.getTransactionDate()).thenReturn(date);
        when(result.getInterestPortion(currency)).thenReturn(value);
        when(result.getAmount(currency)).thenReturn(value);
        when(result.getPrincipalPortion(currency)).thenReturn(zero);
        when(result.getFeeChargesPortion(currency)).thenReturn(zero);
        when(result.getPenaltyChargesPortion(currency)).thenReturn(zero);
        return result;
    }
}
