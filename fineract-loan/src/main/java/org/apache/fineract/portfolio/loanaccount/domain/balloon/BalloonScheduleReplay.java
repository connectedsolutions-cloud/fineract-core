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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;

/** Replays noncash events at their original position, never before a historical borrower payment. */
public final class BalloonScheduleReplay {

    private final List<LoanBalloonOperation> events;
    private final Set<Long> applied = new HashSet<>();
    private final List<LoanRepaymentScheduleInstallment> schedule;
    private final MonetaryCurrency currency;

    private BalloonScheduleReplay(List<LoanBalloonOperation> events, List<LoanRepaymentScheduleInstallment> schedule,
            MonetaryCurrency currency) {
        this.events = events;
        this.schedule = schedule;
        this.currency = currency;
    }

    public static BalloonScheduleReplay begin(List<LoanRepaymentScheduleInstallment> schedule, MonetaryCurrency currency) {
        Loan loan = schedule.isEmpty() ? null : schedule.getFirst().getLoan();
        List<LoanBalloonOperation> events = loan == null || loan.getBalloonOperations() == null ? List.of()
                : loan.getBalloonOperations().stream().filter(LoanBalloonOperation::isExecuted)
                        .sorted(Comparator.comparing(LoanBalloonOperation::getEffectiveDate).thenComparing(LoanBalloonOperation::getId))
                        .toList();
        if (events.isEmpty()) {
            return new BalloonScheduleReplay(events, schedule, currency);
        }
        // Restore later transformations first when a loan has several resolved historical balloons.
        for (var event : events.reversed()) {
            for (var allocation : event.plan().allocations()) {
                allocation.before().restore(BalloonScheduleTransformation.source(schedule, allocation.installment()));
            }
        }
        for (var installment : schedule) {
            if (installment.getBalloonOperationId() != null) {
                setComponents(installment, BalloonComponents.ZERO);
            }
        }
        return new BalloonScheduleReplay(events, schedule, currency);
    }

    public void before(LoanTransaction transaction) {
        for (var event : events) {
            if (!applied.contains(event.getId()) && (event.getEffectiveDate().isBefore(transaction.getTransactionDate())
                    || (event.getEffectiveDate().equals(transaction.getTransactionDate()) && (transaction.getId() == null
                            || event.getAfterTransactionId() == null || transaction.getId() > event.getAfterTransactionId())))) {
                apply(event);
            }
        }
    }

    public void finish() {
        for (var event : events) {
            if (!applied.contains(event.getId())) {
                apply(event);
            }
        }
    }

    private void apply(LoanBalloonOperation event) {
        var destination = schedule.stream().filter(p -> event.getId().equals(p.getBalloonOperationId())).findFirst()
                .orElseThrow(() -> BalloonComponents.rule("replay.destination.missing", "The native balloon obligation is missing"));
        var retained = new ArrayList<>(schedule);
        retained.remove(destination);
        var plan = event.plan();
        // Replay has rebuilt paid portions. Use current snapshots, but preserve the originally approved amounts and
        // dates.
        var allocations = plan.allocations().stream()
                .map(a -> new BalloonScheduleTransformation.Allocation(a.installment(), a.originalDueDate(), a.moved(),
                        BalloonScheduleTransformation.Snapshot.capture(BalloonScheduleTransformation.source(schedule, a.installment()))))
                .toList();
        var replayPlan = new BalloonScheduleTransformation.Plan(plan.effectiveDate(), plan.dueDate(), plan.components(), allocations);
        var generated = BalloonScheduleTransformation.apply(destination.getLoan(), retained, currency, event.getId(), replayPlan);
        setComponents(destination, BalloonComponents.charged(generated));
        BalloonChargeHandling.defer(event);
        applied.add(event.getId());
    }

    private static void setComponents(LoanRepaymentScheduleInstallment p, BalloonComponents c) {
        p.setPrincipal(c.principal());
        p.setInterestCharged(c.interest());
        p.setFeeChargesCharged(c.fee());
        p.setPenaltyCharges(c.penalty());
        p.setInterestAccrued(c.interest());
        p.setFeeAccrued(c.fee());
        p.setPenaltyAccrued(c.penalty());
        p.setPostDueInterestCharged(BigDecimal.ZERO);
    }
}
