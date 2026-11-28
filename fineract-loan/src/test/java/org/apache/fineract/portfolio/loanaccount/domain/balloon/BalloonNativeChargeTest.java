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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.portfolio.loanaccount.domain.FinalLoanMetrics;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanCharge;
import org.apache.fineract.portfolio.loanaccount.domain.LoanInstallmentCharge;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;
import org.apache.fineract.portfolio.loanaccount.domain.LoanSummary;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProductRelatedDetail;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class BalloonNativeChargeTest {

    private final MonetaryCurrency usd = new MonetaryCurrency("USD", 2, 0);
    private MockedStatic<MoneyHelper> money;

    @BeforeEach
    void setup() {
        money = mockStatic(MoneyHelper.class);
        money.when(MoneyHelper::getMathContext).thenReturn(new MathContext(19, RoundingMode.HALF_EVEN));
        money.when(MoneyHelper::getRoundingMode).thenReturn(RoundingMode.HALF_EVEN);
    }

    @AfterEach
    void cleanup() {
        money.close();
    }

    @Test
    void normalCollectionCannotConsumeDeferredDebtAndBalloonCollectionPreservesTheRegularRemainder() {
        var charge = charge("100");
        charge.deferForBalloon(m("40"), null);
        assertAmount("60", charge.getAmountOutstanding(usd));
        charge.updatePaidAmountBy(m("30"), null, Money.zero(usd));
        charge.payBalloonPortion(m("15"), null);
        assertAmount("30", charge.getAmountOutstanding(usd));
        assertEquals(0, new BigDecimal("25").compareTo(charge.getBalloonDeferredAmount()));
        assertAmount("45", charge.getAmountPaid(usd));
        charge.updatePaidAmountBy(m("30"), null, Money.zero(usd));
        assertAmount("0", charge.getAmountOutstanding(usd));
        assertFalse(charge.isPaid());
        charge.payBalloonPortion(m("25"), null);
        assertTrue(charge.isPaid());
        assertAmount("100", charge.getAmountPaid(usd));
        charge.resetPaidAmount(usd);
        assertAmount("100", charge.getAmountOutstanding(usd));
        assertEquals(0, charge.getBalloonDeferredAmount().signum());
    }

    @Test
    void installmentChargeUsesItsOwnDeferredPortionAndRejectsOverpayment() {
        var child = new LoanInstallmentCharge(new BigDecimal("100"), charge("100"), null);
        child.deferForBalloon(m("40"));
        child.updatePaidAmountBy(m("60"), Money.zero(usd));
        assertAmount("0", child.getAmountOutstanding(usd));
        assertFalse(child.isPaid());
        assertThrows(RuntimeException.class, () -> child.payBalloonPortion(m("41")));
        child.payBalloonPortion(m("40"));
        assertTrue(child.isPaid());
        assertAmount("100", child.getAmountPaid(usd));
        child.resetPaidAmount(usd);
        assertAmount("100", child.getAmountOutstanding(usd));
    }

    @Test
    void migratedProjectionPreservesCarriedChargesAndDoesNotRestoreThemOnOldDates() {
        var loan = mock(Loan.class);
        when(loan.getCurrency()).thenReturn(usd);
        when(loan.getId()).thenReturn(42L);
        var detail = mock(LoanProductRelatedDetail.class);
        var originalPrincipal = m("1000");
        when(detail.getPrincipal()).thenReturn(originalPrincipal);
        when(loan.getLoanRepaymentScheduleDetail()).thenReturn(detail);
        var source = new LoanRepaymentScheduleInstallment(loan, 1, LocalDate.of(2026, 9, 1), LocalDate.of(2026, 10, 1),
                new BigDecimal("1000"), BigDecimal.ZERO, new BigDecimal("100"), BigDecimal.ZERO, false, null, null);
        source.setMigrationMetricBaseline(true);
        source.setFeeAccrued(new BigDecimal("100"));
        var rows = new ArrayList<>(List.of(source));
        when(loan.getRepaymentScheduleInstallments()).thenReturn(rows);
        var charge = charge("100");
        charge.setId(9L);
        charge.setLoan(loan);
        charge.setDueDate(source.getDueDate());
        when(loan.getCharges()).thenReturn(Set.of(charge));
        when(loan.getActiveCharges()).thenReturn(Set.of(charge));
        when(loan.getLoanCharges()).thenReturn(Set.of(charge));
        var event = new LoanBalloonOperation();
        event.setId(7L);
        event.setLoan(loan);
        event.setStatus("EXECUTED");
        var plan = BalloonScheduleTransformation.quote(rows, usd, LocalDate.of(2026, 11, 24), LocalDate.of(2027, 1, 1), 90,
                new BalloonComponents(null, null, new BigDecimal("40"), null));
        event.setPlan(plan);
        event.setChargePortions(List.of(new BalloonChargeHandling.Portion(9L, null, new BigDecimal("40"), false)));
        when(loan.getBalloonOperations()).thenReturn(List.of(event));
        var balloon = BalloonScheduleTransformation.apply(loan, rows, usd, 7L, plan);
        BalloonChargeHandling.defer(event);
        var summary = LoanSummary.create(BigDecimal.ZERO);
        when(loan.getSummary()).thenReturn(summary);
        FinalLoanMetrics.refresh(loan);
        assertAmount("60", source.getFeeChargesOutstanding(usd));
        assertAmount("40", balloon.getFeeChargesOutstanding(usd));
        assertEquals(0, new BigDecimal("100").compareTo(summary.getTotalFeeChargesOutstanding()));
        // A real balloon collection remains on the balloon after a subsequent native projection refresh.
        balloon.payFeeChargesComponent(plan.effectiveDate(), m("15"));
        charge.payBalloonPortion(m("15"), null);
        FinalLoanMetrics.refresh(loan);
        assertAmount("60", source.getFeeChargesOutstanding(usd));
        assertAmount("25", balloon.getFeeChargesOutstanding(usd));
        assertEquals(0, new BigDecimal("15").compareTo(summary.getTotalFeeChargesRepaid()));
        assertEquals(0, new BigDecimal("85").compareTo(summary.getTotalFeeChargesOutstanding()));
    }

    @Test
    void oneNativePaymentSettlesBothRegularAndCarriedPartsOfTheSameChargeExactlyOnce() {
        var loan = mock(Loan.class);
        when(loan.getCurrency()).thenReturn(usd);
        var date = LocalDate.of(2026, 11, 24);
        org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil.setTenant(
                new org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant(1L, "test", "Test", "America/El_Salvador", null));
        org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil
                .setActionContext(org.apache.fineract.infrastructure.core.domain.ActionContext.DEFAULT);
        org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil.setBusinessDates(new java.util.HashMap<>(
                java.util.Map.of(org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType.BUSINESS_DATE, date)));
        try {
            var charge = charge("100");
            charge.setId(9L);
            charge.setLoan(loan);
            charge.setDueDate(date.minusDays(10));
            when(loan.getCharges()).thenReturn(Set.of(charge));
            var source = new LoanRepaymentScheduleInstallment(loan, 1, date.minusMonths(1), date.minusDays(10), BigDecimal.ZERO,
                    BigDecimal.ZERO, new BigDecimal("100"), BigDecimal.ZERO, false, null, null);
            source.setFeeAccrued(new BigDecimal("100"));
            var rows = new ArrayList<>(List.of(source));
            var event = new LoanBalloonOperation();
            event.setId(7L);
            event.setLoan(loan);
            event.setStatus("EXECUTED");
            event.setPlan(BalloonScheduleTransformation.quote(rows, usd, date, date.plusMonths(1), 90,
                    new BalloonComponents(null, null, new BigDecimal("40"), null)));
            event.setChargePortions(List.of(new BalloonChargeHandling.Portion(9L, null, new BigDecimal("40"), false)));
            when(loan.getBalloonOperations()).thenReturn(List.of(event));
            BalloonScheduleTransformation.apply(loan, rows, usd, 7L, event.plan());
            BalloonChargeHandling.defer(event);
            var payment = LoanTransaction.repayment(mock(org.apache.fineract.organisation.office.domain.Office.class), m("100"), null,
                    date.plusMonths(1), org.apache.fineract.infrastructure.core.domain.ExternalId.empty());
            payment.updateLoan(loan);
            var processor = new org.apache.fineract.portfolio.loanaccount.domain.transactionprocessor.impl.CredesalPenaltiesFeesInterestPrincipalLoanRepaymentScheduleTransactionProcessor(
                    mock(org.apache.fineract.infrastructure.core.service.ExternalIdFactory.class),
                    mock(org.apache.fineract.portfolio.loanaccount.serialization.LoanChargeValidator.class),
                    mock(org.apache.fineract.portfolio.loanaccount.service.LoanBalanceService.class));
            processor.processLatestTransaction(payment,
                    new org.apache.fineract.portfolio.loanaccount.domain.transactionprocessor.TransactionCtx(usd, rows,
                            new java.util.HashSet<>(Set.of(charge)),
                            new org.apache.fineract.portfolio.loanaccount.domain.transactionprocessor.MoneyHolder(Money.zero(usd)), null));
            assertAmount("100", charge.getAmountPaid(usd));
            assertEquals(0, charge.getBalloonDeferredAmount().signum());
            assertEquals(1, payment.getLoanChargesPaid().size());
            assertEquals(0, new BigDecimal("100").compareTo(payment.getLoanChargesPaid().iterator().next().getAmount()));
            assertEquals(2, payment.getLoanTransactionToRepaymentScheduleMappings().size());
        } finally {
            org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil.reset();
        }
    }

    private LoanCharge charge(String amount) {
        var charge = new LoanCharge();
        charge.setAmount(new BigDecimal(amount));
        charge.setAmountOutstanding(new BigDecimal(amount));
        charge.setAmountPaid(BigDecimal.ZERO);
        charge.setAmountWaived(BigDecimal.ZERO);
        charge.setAmountWrittenOff(BigDecimal.ZERO);
        charge.setActive(true);
        charge.setChargeTime(2);
        charge.setChargeCalculation(1);
        charge.setPenaltyCharge(false);
        return charge;
    }

    private Money m(String value) {
        return Money.of(usd, new BigDecimal(value));
    }

    private void assertAmount(String expected, Money actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual.getAmount()));
    }
}
