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

import static org.apache.fineract.portfolio.loanaccount.domain.balloon.BalloonComponents.rule;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;

/**
 * Native noncash relocation. No paid/waived/write-off field is used to make a source obligation disappear. The
 * immutable plan retains the schedule inputs needed to replay the event after earlier transactions. Accounting
 * recognition, source locks, permissions and forecast recalculation belong to the operation owner.
 */
public final class BalloonScheduleTransformation {

    private BalloonScheduleTransformation() {}

    public record Snapshot(int installment, BalloonComponents charged, BigDecimal interestAccrued, BigDecimal feeAccrued,
            BigDecimal penaltyAccrued, BigDecimal postDueInterest, BigDecimal forecastInterest, boolean obligationsMet,
            LocalDate obligationsMetOnDate) {

        public static Snapshot capture(LoanRepaymentScheduleInstallment period) {
            return new Snapshot(period.getInstallmentNumber(), BalloonComponents.charged(period), period.getInterestAccrued(),
                    period.getFeeAccrued(), period.getPenaltyAccrued(), period.getPostDueInterestCharged(),
                    period.getMigrationInterestForecast(), period.isObligationsMet(), period.getObligationsMetOnDate());
        }

        public void restore(LoanRepaymentScheduleInstallment period) {
            period.setPrincipal(charged.principal());
            period.setInterestCharged(charged.interest());
            period.setFeeChargesCharged(charged.fee());
            period.setPenaltyCharges(charged.penalty());
            period.setInterestAccrued(interestAccrued);
            period.setFeeAccrued(feeAccrued);
            period.setPenaltyAccrued(penaltyAccrued);
            period.setPostDueInterestCharged(postDueInterest);
            period.setMigrationInterestForecast(forecastInterest);
            period.setObligationsMet(obligationsMet);
            period.setObligationsMetOnDate(obligationsMetOnDate);
        }
    }

    public record Allocation(int installment, LocalDate originalDueDate, BalloonComponents moved, Snapshot before) {
    }

    public record Plan(LocalDate effectiveDate, LocalDate dueDate, BalloonComponents components, List<Allocation> allocations) {

        public Plan {
            allocations = List.copyOf(allocations);
        }
    }

    /** Component-level entry always allocates oldest eligible debt first. It never mutates the input schedule. */
    public static Plan quote(List<LoanRepaymentScheduleInstallment> schedule, MonetaryCurrency currency, LocalDate effectiveDate,
            LocalDate dueDate, int maximumExtensionDays, BalloonComponents request) {
        Objects.requireNonNull(effectiveDate, "effectiveDate");
        Objects.requireNonNull(dueDate, "dueDate");
        request = request.atScale(currency.getDigitsAfterDecimal());
        if (request.total().signum() <= 0) {
            throw rule("positive.amount.required", "Select a positive overdue amount to move");
        }
        if (maximumExtensionDays <= 0) {
            throw rule("extension.limit.required", "Configure a positive maximum balloon extension before activation");
        }
        LocalDate lastRegular = schedule.stream().filter(p -> p.getBalloonOperationId() == null)
                .map(LoanRepaymentScheduleInstallment::getDueDate).max(Comparator.naturalOrder()).orElse(effectiveDate);
        LocalDate extensionBase = lastRegular.isAfter(effectiveDate) ? lastRegular : effectiveDate;
        if (!dueDate.isAfter(effectiveDate) || dueDate.isBefore(lastRegular)
                || ChronoUnit.DAYS.between(extensionBase, dueDate) > maximumExtensionDays) {
            throw rule("due.date.invalid", "Balloon date must follow today, respect regular maturity and the configured extension limit");
        }
        if (schedule.stream().anyMatch(p -> p.getBalloonOperationId() != null && p.getTotalOutstanding(currency).isGreaterThanZero())) {
            throw rule("outstanding.balloon.exists",
                    "A loan can have only one outstanding balloon; amend it through a separate reviewed operation");
        }
        List<Allocation> allocations = new ArrayList<>();
        BalloonComponents remaining = request;
        for (var period : schedule.stream().filter(p -> p.getBalloonOperationId() == null && p.getDueDate().isBefore(effectiveDate))
                .sorted(Comparator.comparing(LoanRepaymentScheduleInstallment::getDueDate)
                        .thenComparing(LoanRepaymentScheduleInstallment::getInstallmentNumber))
                .toList()) {
            BalloonComponents selected = remaining.min(BalloonComponents.recognizedOutstanding(period, currency));
            if (selected.total().signum() > 0) {
                allocations.add(new Allocation(period.getInstallmentNumber(), period.getDueDate(), selected, Snapshot.capture(period)));
                remaining = remaining.subtract(selected);
            }
        }
        if (remaining.total().signum() > 0) {
            throw rule("amount.exceeds.overdue", "A selected component exceeds its available overdue balance");
        }
        return new Plan(effectiveDate, dueDate, request, allocations);
    }

    /** Apply only after the owner validates recognition, source version and zero-accrual eligibility under lock. */
    public static LoanRepaymentScheduleInstallment apply(Loan loan, List<LoanRepaymentScheduleInstallment> schedule,
            MonetaryCurrency currency, Long operationId, Plan plan) {
        Objects.requireNonNull(operationId, "operationId");
        if (schedule.stream().anyMatch(p -> operationId.equals(p.getBalloonOperationId()))) {
            throw rule("already.applied", "This balloon already exists in the native schedule");
        }
        // Validate every row before touching any in-memory financial state.
        for (Allocation allocation : plan.allocations()) {
            var period = source(schedule, allocation.installment());
            if (!Snapshot.capture(period).equals(allocation.before())) {
                throw rule("stale.schedule", "The source schedule changed; refresh the proposal");
            }
            BalloonComponents.recognizedOutstanding(period, currency).subtract(allocation.moved());
            subtractAccrued(period.getInterestAccrued(), BalloonComponents.nativeInterestMoved(period, allocation.moved().interest()));
            subtractAccrued(period.getFeeAccrued(), allocation.moved().fee());
            subtractAccrued(period.getPenaltyAccrued(), allocation.moved().penalty());
        }
        for (Allocation allocation : plan.allocations()) {
            relocate(source(schedule, allocation.installment()), allocation.moved(), currency);
        }
        int number = schedule.stream().mapToInt(LoanRepaymentScheduleInstallment::getInstallmentNumber).max().orElse(0) + 1;
        var moved = plan.components();
        var balloon = new LoanRepaymentScheduleInstallment(loan, number, plan.effectiveDate(), plan.dueDate(), moved.principal(),
                moved.interest(), moved.fee(), moved.penalty(), false, null, BigDecimal.ZERO);
        balloon.setBalloonOperationId(operationId);
        balloon.setBalloonEffectiveDate(plan.effectiveDate());
        balloon.setAdditional(true);
        balloon.setInterestAccrued(moved.interest());
        balloon.setFeeAccrued(moved.fee());
        balloon.setPenaltyAccrued(moved.penalty());
        schedule.add(balloon);
        return balloon;
    }

    private static void relocate(LoanRepaymentScheduleInstallment source, BalloonComponents moved, MonetaryCurrency currency) {
        var nativeInterestMoved = BalloonComponents.nativeInterestMoved(source, moved.interest());
        var remainder = BalloonComponents.charged(source).subtract(moved);
        source.setPrincipal(remainder.principal());
        source.setInterestCharged(remainder.interest());
        source.setFeeChargesCharged(remainder.fee());
        source.setPenaltyCharges(remainder.penalty());
        source.setInterestAccrued(subtractAccrued(source.getInterestAccrued(), nativeInterestMoved));
        source.setFeeAccrued(subtractAccrued(source.getFeeAccrued(), moved.fee()));
        source.setPenaltyAccrued(subtractAccrued(source.getPenaltyAccrued(), moved.penalty()));
        // Paid post-due amounts must remain distinguishable from carried, already recognized interest.
        source.setPostDueInterestCharged(
                nonNegative(source.getPostDueInterestCharged()).subtract(nativeInterestMoved).max(BigDecimal.ZERO));
        source.setBalloonRestructured(true);
        source.setObligationsMet(source.getTotalOutstanding(currency).isZero());
        if (source.isObligationsMet()) {
            source.setObligationsMetOnDate(null); // Noncash relocation is never a payment date.
        }
    }

    private static BigDecimal subtractAccrued(BigDecimal accrued, BigDecimal amount) {
        if (amount.signum() == 0) {
            return accrued;
        }
        if (nonNegative(accrued).compareTo(amount) < 0) {
            throw rule("unrecognized.component", "Selected interest, fees and penalties must already be recognized as receivables");
        }
        return nonNegative(accrued).subtract(amount);
    }

    private static BigDecimal nonNegative(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    public static LoanRepaymentScheduleInstallment source(List<LoanRepaymentScheduleInstallment> schedule, int installment) {
        return schedule.stream().filter(p -> p.getInstallmentNumber() == installment).findFirst()
                .orElseThrow(() -> rule("source.missing", "A source installment is missing; native replay cannot continue"));
    }
}
