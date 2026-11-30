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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.domain.ActionContext;
import org.apache.fineract.infrastructure.core.domain.ExternalId;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ExternalIdFactory;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.apache.fineract.portfolio.loanaccount.domain.transactionprocessor.MoneyHolder;
import org.apache.fineract.portfolio.loanaccount.domain.transactionprocessor.TransactionCtx;
import org.apache.fineract.portfolio.loanaccount.domain.transactionprocessor.impl.CredesalPenaltiesFeesInterestPrincipalLoanRepaymentScheduleTransactionProcessor;
import org.apache.fineract.portfolio.loanaccount.serialization.LoanChargeValidator;
import org.apache.fineract.portfolio.loanaccount.service.LoanBalanceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

class BalloonScheduleTransformationTest {

    private static final MonetaryCurrency USD = new MonetaryCurrency("USD", 2, 1);
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 24);
    private static final LocalDate MATURITY = LocalDate.of(2027, 1, 1);
    private MockedStatic<MoneyHelper> money;
    private Loan loan;

    @BeforeEach
    void setup() {
        money = Mockito.mockStatic(MoneyHelper.class);
        money.when(MoneyHelper::getMathContext).thenReturn(new MathContext(19, RoundingMode.HALF_EVEN));
        money.when(MoneyHelper::getRoundingMode).thenReturn(RoundingMode.HALF_EVEN);
        ThreadLocalContextUtil.setTenant(new FineractPlatformTenant(1L, "sandbox", "Sandbox", "America/El_Salvador", null));
        ThreadLocalContextUtil.setActionContext(ActionContext.DEFAULT);
        ThreadLocalContextUtil.setBusinessDates(new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, TODAY)));
        loan = mock(Loan.class);
    }

    @AfterEach
    void cleanup() {
        money.close();
        ThreadLocalContextUtil.reset();
    }

    @Test
    void relocationConservesNativeDebtAndPrincipalWithoutFakingPayment() {
        var schedule = schedule();
        var before = total(schedule);
        var plan = quote(schedule, components("200", "30", "5", "10"));
        var balloon = BalloonScheduleTransformation.apply(loan, schedule, USD, 7L, plan);
        assertEquals(0, before.compareTo(total(schedule)));
        assertEquals(0, new BigDecimal("1000").compareTo(
                schedule.stream().map(p -> p.getPrincipalOutstanding(USD).getAmount()).reduce(BigDecimal.ZERO, BigDecimal::add)));
        assertEquals(0, new BigDecimal("245").compareTo(balloon.getTotalOutstanding(USD).getAmount()));
        assertTrue(schedule.getFirst().isBalloonRestructured());
        assertNull(schedule.getFirst().getPrincipalCompleted());
        assertNull(schedule.getFirst().getObligationsMetOnDate());
        assertEquals(7L, balloon.getBalloonOperationId());
        assertEquals(TODAY, balloon.getBalloonEffectiveDate());
        assertEquals(MATURITY, balloon.getDueDate());
    }

    @Test
    void principalOnlyDoesNotClearAnInstallmentWithResidualInterest() {
        var schedule = schedule();
        BalloonScheduleTransformation.apply(loan, schedule, USD, 7L, quote(schedule, components("200", "0", "0", "0")));
        assertFalse(schedule.getFirst().isObligationsMet());
        assertEquals(0, new BigDecimal("15").compareTo(schedule.getFirst().getTotalOutstanding(USD).getAmount()));
    }

    @Test
    void nativeArrearsProjectionExcludesDeferredPrincipalButPreservesResidualComponents() {
        var schedule = schedule();
        when(loan.getCurrency()).thenReturn(USD);
        when(loan.getRepaymentScheduleInstallments()).thenReturn(schedule);
        var arrears = new org.apache.fineract.portfolio.loanaccount.service.LoanArrearsAgingServiceImpl(
                mock(org.springframework.jdbc.core.JdbcTemplate.class),
                mock(org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService.class),
                mock(org.apache.fineract.infrastructure.core.service.database.DatabaseSpecificSQLGenerator.class));
        assertEquals(0, new BigDecimal("245").compareTo(arrears.calculateArrearsForLoan(loan).getTotalOverdue()));
        BalloonScheduleTransformation.apply(loan, schedule, USD, 7L, quote(schedule, components("200", "0", "0", "0")));
        var remaining = arrears.calculateArrearsForLoan(loan);
        assertEquals(0, new BigDecimal("45").compareTo(remaining.getTotalOverdue()));
        assertEquals(0, BigDecimal.ZERO.compareTo(remaining.getPrincipalOverdue()));
        assertEquals(LocalDate.of(2026, 10, 1), remaining.getOverDueSince());
        assertNull(schedule.getFirst().getObligationsMetOnDate());
    }

    @Test
    void componentEntryConsumesOldestRowsAndQuoteDoesNotMutateThem() {
        var schedule = schedule();
        var before = total(schedule);
        var plan = quote(schedule, components("150", "10", "0", "0"));
        assertEquals(0, before.compareTo(total(schedule)));
        assertEquals(List.of(1, 2), plan.allocations().stream().map(BalloonScheduleTransformation.Allocation::installment).toList());
        assertEquals(0, new BigDecimal("100").compareTo(plan.allocations().getFirst().moved().principal()));
        assertEquals(0, new BigDecimal("50").compareTo(plan.allocations().getLast().moved().principal()));
    }

    @Test
    void stalePlanAndUnrecognizedComponentsFailBeforeAnyMutation() {
        var schedule = schedule();
        var plan = quote(schedule, components("200", "30", "5", "10"));
        schedule.getLast().setPrincipal(new BigDecimal("799"));
        // An unrelated row is guarded by the operation fingerprint, not by this allocation-only transformation.
        schedule.get(1).setFeeAccrued(BigDecimal.ZERO);
        var before = total(schedule);
        assertThrows(RuntimeException.class, () -> BalloonScheduleTransformation.apply(loan, schedule, USD, 7L, plan));
        assertEquals(0, before.compareTo(total(schedule)));
        assertNull(schedule.getFirst().getBalloonOperationId());
    }

    @Test
    void nativeCollectionAllocatesToBalloonWithoutReassessingTheDebt() {
        var schedule = schedule();
        var balloon = BalloonScheduleTransformation.apply(loan, schedule, USD, 7L, quote(schedule, components("200", "30", "5", "10")));
        var processor = new CredesalPenaltiesFeesInterestPrincipalLoanRepaymentScheduleTransactionProcessor(mock(ExternalIdFactory.class),
                mock(LoanChargeValidator.class), mock(LoanBalanceService.class));
        var payment = LoanTransaction.repayment(mock(Office.class), Money.of(USD, new BigDecimal("100")), null, MATURITY,
                ExternalId.empty());
        processor.processLatestTransaction(payment,
                new TransactionCtx(USD, new ArrayList<>(List.of(balloon)), new HashSet<>(), new MoneyHolder(Money.zero(USD)), null));
        assertEquals(0, new BigDecimal("145").compareTo(balloon.getTotalOutstanding(USD).getAmount()));
        assertEquals(0, new BigDecimal("55").compareTo(payment.getPrincipalPortion(USD).getAmount()));
        assertEquals(0, new BigDecimal("30").compareTo(payment.getInterestPortion(USD).getAmount()));
        assertEquals(1, payment.getLoanTransactionToRepaymentScheduleMappings().size());
        assertSame(balloon,
                payment.getLoanTransactionToRepaymentScheduleMappings().iterator().next().getLoanRepaymentScheduleInstallment());
    }

    @Test
    void rejectsMissingLimitsFutureDebtOverAllocationAndSecondOutstandingBalloon() {
        var schedule = schedule();
        assertThrows(RuntimeException.class,
                () -> BalloonScheduleTransformation.quote(schedule, USD, TODAY, MATURITY, 0, components("100", "0", "0", "0")));
        assertThrows(RuntimeException.class, () -> quote(schedule, components("201", "0", "0", "0")));
        assertThrows(RuntimeException.class, () -> quote(schedule, components("0", "30.001", "0", "0")));
        assertThrows(RuntimeException.class,
                () -> BalloonScheduleTransformation.quote(schedule, USD, TODAY, TODAY.plusYears(2), 90, components("100", "0", "0", "0")));
        BalloonScheduleTransformation.apply(loan, schedule, USD, 7L, quote(schedule, components("100", "0", "0", "0")));
        assertThrows(RuntimeException.class, () -> quote(schedule, components("100", "0", "0", "0")));
    }

    @Test
    void replayPreservesEarlierPaymentThenReappliesNoncashRelocationBeforeLaterPayment() {
        var schedule = schedule();
        var processor = new CredesalPenaltiesFeesInterestPrincipalLoanRepaymentScheduleTransactionProcessor(mock(ExternalIdFactory.class),
                mock(LoanChargeValidator.class), mock(LoanBalanceService.class));
        var before = LoanTransaction.repayment(mock(Office.class), Money.of(USD, new BigDecimal("45")), null, TODAY.minusDays(1),
                ExternalId.empty());
        processor.processLatestTransaction(before,
                new TransactionCtx(USD, schedule, new HashSet<>(), new MoneyHolder(Money.zero(USD)), null));
        // Existing penalties/fees/interest have actually been collected before the event.
        var plan = quote(schedule, components("200", "0", "0", "0"));
        var event = new LoanBalloonOperation();
        event.setId(7L);
        event.setLoan(loan);
        event.setStatus("EXECUTED");
        event.setPlan(plan);
        when(loan.getBalloonOperations()).thenReturn(List.of(event));
        var balloon = BalloonScheduleTransformation.apply(loan, schedule, USD, 7L, plan);
        var replay = BalloonScheduleReplay.begin(schedule, USD);
        for (var p : schedule) {
            p.resetDerivedComponents();
        }
        replay.before(before);
        processor.processLatestTransaction(before,
                new TransactionCtx(USD, schedule, new HashSet<>(), new MoneyHolder(Money.zero(USD)), null));
        assertEquals(0, new BigDecimal("30").compareTo(before.getInterestPortion(USD).getAmount()));
        var after = LoanTransaction.repayment(mock(Office.class), Money.of(USD, new BigDecimal("100")), null, MATURITY, ExternalId.empty());
        replay.before(after);
        processor.processLatestTransaction(after,
                new TransactionCtx(USD, schedule, new HashSet<>(), new MoneyHolder(Money.zero(USD)), null));
        replay.finish();
        assertEquals(0, new BigDecimal("200").compareTo(balloon.getPrincipalOutstanding(USD).getAmount()));
        assertEquals(0, new BigDecimal("700").compareTo(schedule.get(2).getPrincipalOutstanding(USD).getAmount()));
        // Replaying again is deterministic and does not move the same principal twice.
        var again = BalloonScheduleReplay.begin(schedule, USD);
        for (var p : schedule) {
            p.resetDerivedComponents();
        }
        again.before(before);
        processor.processLatestTransaction(before,
                new TransactionCtx(USD, schedule, new HashSet<>(), new MoneyHolder(Money.zero(USD)), null));
        again.before(after);
        processor.processLatestTransaction(after,
                new TransactionCtx(USD, schedule, new HashSet<>(), new MoneyHolder(Money.zero(USD)), null));
        again.finish();
        assertEquals(0, new BigDecimal("900").compareTo(total(schedule)));
    }

    @Test
    void previouslyPaidAccruedInterestCannotBeCarriedAsANewReceivable() {
        var rows = schedule();
        var source = rows.getFirst();
        source.setInterestCharged(new BigDecimal("100"));
        source.setInterestAccrued(new BigDecimal("80"));
        source.setInterestPaid(new BigDecimal("50"));
        rows.get(1).setInterestAccrued(BigDecimal.ZERO);
        assertEquals(0, new BigDecimal("30").compareTo(BalloonComponents.recognizedOutstanding(source, USD).interest()));
        assertThrows(RuntimeException.class, () -> quote(rows, components("0", "50", "0", "0")));
        var plan = quote(rows, components("0", "30", "0", "0"));
        var balloon = BalloonScheduleTransformation.apply(loan, rows, USD, 7L, plan);
        assertEquals(0, new BigDecimal("30").compareTo(balloon.getInterestOutstanding(USD).getAmount()));
        assertEquals(0, BalloonComponents.recognizedOutstanding(source, USD).interest().signum());
        assertEquals(0, new BigDecimal("20").compareTo(source.getInterestOutstanding(USD).getAmount()));
    }

    @Test
    void sourceOpeningAndEarlierNativeAccrualBelongToTheirOwningInstallment() {
        var source = period(1, LocalDate.of(2026, 9, 2), components("273.86", "249.30", "0", "0"));
        source.setMigrationMetricBaseline(true);
        source.setMigrationInterestForecast(BigDecimal.ZERO);
        source.setInterestPaid(new BigDecimal("108.62"));
        source.setPostDueInterestCharged(new BigDecimal("189.38"));
        source.setInterestAccrued(new BigDecimal("189.38"));
        var rows = new ArrayList<>(List.of(source));
        var before = BalloonScheduleTransformation.Snapshot.capture(source);
        assertEquals(0, new BigDecimal("140.68").compareTo(BalloonComponents.recognizedOutstanding(source, USD).interest()));
        var plan = quote(rows, components("273.86", "140.68", "0", "0"));
        var balloon = BalloonScheduleTransformation.apply(loan, rows, USD, 7L, plan);
        assertTrue(source.isObligationsMet());
        assertEquals(0, source.getTotalOutstanding(USD).getAmount().signum());
        assertEquals(0, new BigDecimal("414.54").compareTo(balloon.getTotalOutstanding(USD).getAmount()));
        assertEquals(0, new BigDecimal("108.62").compareTo(source.getInterestPaid()));
        assertEquals(0, BalloonComponents.recognizedOutstanding(source, USD).interest().signum());
        assertEquals(LocalDate.of(2026, 9, 2), source.getDueDate());
        assertNull(source.getObligationsMetOnDate());
        before.restore(source);
        assertEquals(before, BalloonScheduleTransformation.Snapshot.capture(source));
        assertEquals(0, new BigDecimal("140.68").compareTo(BalloonComponents.recognizedOutstanding(source, USD).interest()));
    }

    @Test
    void sourceOpeningCanBeCarriedWithoutCreatingANativeAccrualCounter() {
        var source = period(1, LocalDate.of(2026, 9, 2), components("0", "100", "0", "0"));
        source.setMigrationMetricBaseline(true);
        source.setMigrationInterestForecast(BigDecimal.ZERO);
        source.setInterestPaid(new BigDecimal("20"));
        source.setInterestAccrued(BigDecimal.ZERO);
        var rows = new ArrayList<>(List.of(source));
        BalloonScheduleTransformation.apply(loan, rows, USD, 7L, quote(rows, components("0", "80", "0", "0")));
        assertTrue(source.isObligationsMet());
        assertNull(source.getInterestAccrued());
        assertEquals(0, BalloonComponents.recognizedOutstanding(source, USD).interest().signum());
    }

    @Test
    void sourceOpeningDoesNotMakeUnrecognizedNativeInterestEligible() {
        var source = period(1, LocalDate.of(2026, 9, 2), components("0", "100", "0", "0"));
        source.setMigrationMetricBaseline(true);
        source.setMigrationInterestForecast(BigDecimal.ZERO);
        source.setPostDueInterestCharged(new BigDecimal("40"));
        source.setInterestAccrued(new BigDecimal("10"));
        var rows = new ArrayList<>(List.of(source));
        assertEquals(0, new BigDecimal("70").compareTo(BalloonComponents.recognizedOutstanding(source, USD).interest()));
        assertThrows(RuntimeException.class, () -> quote(rows, components("0", "100", "0", "0")));
        BalloonScheduleTransformation.apply(loan, rows, USD, 7L, quote(rows, components("0", "70", "0", "0")));
        assertEquals(0, new BigDecimal("30").compareTo(source.getInterestOutstanding(USD).getAmount()));
        assertEquals(0, new BigDecimal("30").compareTo(source.getPostDueInterestCharged()));
        assertEquals(0, BalloonComponents.recognizedOutstanding(source, USD).interest().signum());
    }

    @Test
    void maturityIncludesTheAdditionalBalloonDuringNativeBalanceRefresh() {
        var rows = schedule();
        BalloonScheduleTransformation.apply(loan, rows, USD, 7L, quote(rows, components("200", "0", "0", "0")));
        when(loan.getRepaymentScheduleInstallments()).thenReturn(rows);
        when(loan.determineExpectedMaturityDate()).thenCallRealMethod();
        assertEquals(MATURITY, loan.determineExpectedMaturityDate());
    }

    private BalloonScheduleTransformation.Plan quote(List<LoanRepaymentScheduleInstallment> schedule, BalloonComponents request) {
        return BalloonScheduleTransformation.quote(schedule, USD, TODAY, MATURITY, 90, request);
    }

    private List<LoanRepaymentScheduleInstallment> schedule() {
        return new ArrayList<>(List.of(period(1, LocalDate.of(2026, 10, 1), components("100", "10", "0", "5")),
                period(2, LocalDate.of(2026, 11, 1), components("100", "20", "5", "5")),
                period(3, LocalDate.of(2026, 12, 1), components("800", "0", "0", "0"))));
    }

    private LoanRepaymentScheduleInstallment period(int number, LocalDate due, BalloonComponents components) {
        var p = new LoanRepaymentScheduleInstallment(loan, number, due.minusMonths(1), due, components.principal(), components.interest(),
                components.fee(), components.penalty(), false, null, BigDecimal.ZERO);
        p.setInterestAccrued(components.interest());
        p.setFeeAccrued(components.fee());
        p.setPenaltyAccrued(components.penalty());
        return p;
    }

    private static BalloonComponents components(String p, String i, String f, String penalty) {
        return new BalloonComponents(new BigDecimal(p), new BigDecimal(i), new BigDecimal(f), new BigDecimal(penalty));
    }

    private static BigDecimal total(List<LoanRepaymentScheduleInstallment> schedule) {
        return schedule.stream().map(p -> p.getTotalOutstanding(USD).getAmount()).reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
