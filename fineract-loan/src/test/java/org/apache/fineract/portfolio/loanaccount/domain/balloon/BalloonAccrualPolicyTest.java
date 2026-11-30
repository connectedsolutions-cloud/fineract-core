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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.domain.ActionContext;
import org.apache.fineract.infrastructure.core.domain.ExternalId;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.portfolio.common.domain.DaysInYearType;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionToRepaymentScheduleMapping;
import org.apache.fineract.portfolio.loanaccount.domain.transactionprocessor.PostDueAccruedInterestCalculator;
import org.apache.fineract.portfolio.loanproduct.domain.InterestCalculationPeriodMethod;
import org.apache.fineract.portfolio.loanproduct.domain.InterestMethod;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProductRelatedDetail;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

class BalloonAccrualPolicyTest {

    private final MonetaryCurrency usd = new MonetaryCurrency("USD", 2, 1);
    private final LocalDate covered = LocalDate.of(2026, 11, 20);
    private final LocalDate effective = LocalDate.of(2026, 11, 24);
    private MockedStatic<MoneyHelper> money;
    private Loan loan;
    private List<LoanTransaction> transactions;
    private ArrayList<LoanRepaymentScheduleInstallment> schedule;
    private LoanBalloonOperation event;

    @BeforeEach
    void setup() {
        money = Mockito.mockStatic(MoneyHelper.class);
        money.when(MoneyHelper::getMathContext).thenReturn(new MathContext(19, RoundingMode.HALF_EVEN));
        money.when(MoneyHelper::getRoundingMode).thenReturn(RoundingMode.HALF_EVEN);
        ThreadLocalContextUtil.setTenant(new FineractPlatformTenant(1L, "sandbox", "Sandbox", "America/El_Salvador", null));
        ThreadLocalContextUtil.setActionContext(ActionContext.DEFAULT);
        ThreadLocalContextUtil.setBusinessDates(new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, effective)));
        loan = mock(Loan.class);
        var terms = mock(LoanProductRelatedDetail.class);
        when(loan.getLoanProductRelatedDetail()).thenReturn(terms);
        when(terms.getAnnualNominalInterestRate()).thenReturn(new BigDecimal("36.5"));
        when(terms.getInterestMethod()).thenReturn(InterestMethod.DECLINING_BALANCE);
        when(terms.getInterestCalculationPeriodMethod()).thenReturn(InterestCalculationPeriodMethod.DAILY);
        when(terms.fetchDaysInYearType()).thenReturn(DaysInYearType.DAYS_365);
        transactions = new ArrayList<>();
        when(loan.getLoanTransactions()).thenReturn(transactions);
        var original = new LoanRepaymentScheduleInstallment(loan, 1, covered.minusMonths(1), covered, new BigDecimal("1000"),
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, false, null, BigDecimal.ZERO);
        schedule = new ArrayList<>(List.of(original));
        var plan = BalloonScheduleTransformation.quote(schedule, usd, effective, effective.plusMonths(1), 90,
                new BalloonComponents(new BigDecimal("200"), null, null, null));
        event = new LoanBalloonOperation();
        event.setId(7L);
        event.setLoan(loan);
        event.setStatus("EXECUTED");
        event.setPlan(plan);
        when(loan.getBalloonOperations()).thenReturn(List.of(event));
        BalloonScheduleTransformation.apply(loan, schedule, usd, 7L, plan);
    }

    @AfterEach
    void cleanup() {
        money.close();
        ThreadLocalContextUtil.reset();
    }

    @Test
    void nativeAccrualSplitsAtEffectiveDateWithoutErasingEarlierEarnings() {
        var value = new PostDueAccruedInterestCalculator().calculateAccruableThrough(loan, usd, schedule, effective.plusDays(2));
        assertEquals(0, new BigDecimal("5.60").compareTo(value.getAmount()));
    }

    @Test
    void payingNonInterestBearingBalloonDoesNotReduceInterestOnRemainingRegularPrincipal() {
        var balloon = schedule.getLast();
        var payment = LoanTransaction.repayment(mock(Office.class), Money.of(usd, new BigDecimal("100")), null, effective.plusDays(1),
                ExternalId.empty());
        var principal = balloon.payPrincipalComponent(payment.getTransactionDate(), Money.of(usd, new BigDecimal("100")));
        payment.updateComponents(principal, Money.zero(usd), Money.zero(usd), Money.zero(usd));
        payment.updateLoanTransactionToRepaymentScheduleMappings(List.of(LoanTransactionToRepaymentScheduleMapping.createFrom(payment,
                balloon, principal, Money.zero(usd), Money.zero(usd), Money.zero(usd))));
        transactions.add(payment);
        var value = new PostDueAccruedInterestCalculator().calculateAccruableThrough(loan, usd, schedule, effective.plusDays(2));
        assertEquals(0, new BigDecimal("5.60").compareTo(value.getAmount()));
    }

    @Test
    void carryingOpeningInterestDoesNotPretendItWasNativeMaterializedInterest() {
        var source = schedule.getFirst();
        source.setMigrationMetricBaseline(true);
        source.setMigrationInterestForecast(BigDecimal.ZERO);
        source.setInterestCharged(new BigDecimal("100"));
        source.setPostDueInterestCharged(new BigDecimal("40"));
        source.setInterestAccrued(new BigDecimal("10"));
        var plan = BalloonScheduleTransformation.quote(List.of(source), usd, effective, effective.plusMonths(1), 90,
                new BalloonComponents(null, new BigDecimal("70"), null, null));
        event.setPlan(plan);
        assertEquals(0, new BigDecimal("10").compareTo(BalloonAccrualPolicy.carriedMaterializedInterest(loan, usd).getAmount()));
    }

    @Test
    void balloonOnlyPrincipalNeverGeneratesNewInterestEvenAfterMaturity() {
        var regular = schedule.getFirst();
        regular.setPrincipalCompleted(new BigDecimal("800"));
        var bearing = BalloonAccrualPolicy.bearingPrincipal(loan, usd, Money.of(usd, new BigDecimal("200")), effective.plusYears(1));
        assertEquals(0, bearing.getAmount().signum());
    }
}
