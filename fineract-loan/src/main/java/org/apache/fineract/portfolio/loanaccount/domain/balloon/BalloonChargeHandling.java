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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanCharge;
import org.apache.fineract.portfolio.loanaccount.domain.LoanChargePaidBy;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;

/** Connects carried fee/penalty obligations to their original native charge records. */
public final class BalloonChargeHandling {

    private BalloonChargeHandling() {}

    public record Portion(Long chargeId, Integer installmentNumber, BigDecimal amount, boolean penalty) {
    }

    public static List<Portion> quote(Loan loan, BalloonScheduleTransformation.Plan plan) {
        List<Portion> result = new ArrayList<>();
        Map<String, BigDecimal> reserved = new HashMap<>();
        var currency = loan.getCurrency();
        for (var allocation : plan.allocations()) {
            var source = BalloonScheduleTransformation.source(loan.getRepaymentScheduleInstallments(), allocation.installment());
            for (boolean penalty : new boolean[] { false, true }) {
                BigDecimal remaining = penalty ? allocation.moved().penalty() : allocation.moved().fee();
                for (var charge : loan.getCharges().stream()
                        .filter(c -> c.isActive() && !c.isDueAtDisbursement() && c.isPenaltyCharge() == penalty)
                        .sorted(Comparator.comparing(LoanCharge::getId)).toList()) {
                    Integer installment = charge.isInstalmentFee() ? source.getInstallmentNumber() : null;
                    BigDecimal available;
                    if (installment != null) {
                        var child = charge.getInstallmentLoanCharge(installment);
                        if (child == null) {
                            continue;
                        }
                        available = child.getAmountOutstanding(currency).getAmount();
                    } else {
                        if (!charge.isDueInPeriod(source.getFromDate(), source.getDueDate(),
                                source.isFirstNormalInstallment(loan.getRepaymentScheduleInstallments()))) {
                            continue;
                        }
                        available = charge.getAmountOutstanding(currency).getAmount();
                    }
                    String key = charge.getId() + ":" + installment;
                    available = available.subtract(reserved.getOrDefault(key, BigDecimal.ZERO));
                    BigDecimal selected = available.min(remaining).max(BigDecimal.ZERO);
                    if (selected.signum() > 0) {
                        result.add(new Portion(charge.getId(), installment, selected, penalty));
                        reserved.merge(key, selected, BigDecimal::add);
                        remaining = remaining.subtract(selected);
                    }
                }
                if (remaining.signum() > 0) {
                    throw BalloonComponents.rule("charge.provenance.missing", "A fee or penalty has no complete native charge provenance");
                }
            }
        }
        return result;
    }

    public static void defer(LoanBalloonOperation event) {
        for (Portion p : event.chargePortions()) {
            charge(event.getLoan(), p.chargeId()).deferForBalloon(Money.of(event.getLoan().getCurrency(), p.amount()),
                    p.installmentNumber());
        }
    }

    /** Returns portions settled here so the generic processor only settles the remaining regular charge payment. */
    public static BalloonComponents settle(LoanTransaction transaction) {
        Loan loan = transaction.getLoan();
        if (loan == null || loan.getBalloonOperations() == null) {
            return BalloonComponents.ZERO;
        }
        var currency = loan.getCurrency();
        BigDecimal settledFee = BigDecimal.ZERO;
        BigDecimal settledPenalty = BigDecimal.ZERO;
        for (var mapping : transaction.getLoanTransactionToRepaymentScheduleMappings()) {
            Long eventId = mapping.getLoanRepaymentScheduleInstallment().getBalloonOperationId();
            if (eventId == null) {
                continue;
            }
            var event = loan.getBalloonOperations().stream().filter(e -> Objects.equals(eventId, e.getId())).findFirst()
                    .orElseThrow(() -> BalloonComponents.rule("charge.owner.missing", "Balloon charge owner is missing"));
            for (boolean penalty : new boolean[] { false, true }) {
                BigDecimal remaining = penalty ? mapping.getPenaltyChargesPortion(currency).getAmount()
                        : mapping.getFeeChargesPortion(currency).getAmount();
                BigDecimal original = remaining;
                for (var p : event.chargePortions()) {
                    if (p.penalty() != penalty || remaining.signum() == 0) {
                        continue;
                    }
                    var charge = charge(loan, p.chargeId());
                    BigDecimal available = p.installmentNumber() == null ? charge.getBalloonDeferredAmount()
                            : charge.getInstallmentLoanCharge(p.installmentNumber()).getBalloonDeferredAmount();
                    BigDecimal selected = remaining.min(available).min(p.amount());
                    if (selected.signum() <= 0) {
                        continue;
                    }
                    charge.payBalloonPortion(Money.of(currency, selected), p.installmentNumber());
                    var existing = transaction.getLoanChargesPaid().stream().filter(
                            pb -> pb.getLoanCharge().equals(charge) && Objects.equals(pb.getInstallmentNumber(), p.installmentNumber()))
                            .findFirst();
                    if (existing.isPresent()) {
                        existing.get().setAmount(existing.get().getAmount().add(selected));
                    } else {
                        transaction.getLoanChargesPaid().add(new LoanChargePaidBy(transaction, charge, selected, p.installmentNumber()));
                    }
                    remaining = remaining.subtract(selected);
                }
                if (remaining.signum() > 0) {
                    throw BalloonComponents.rule("charge.collection.unallocated", "Balloon charge collection is not fully linked");
                }
                if (penalty) {
                    settledPenalty = settledPenalty.add(original);
                } else {
                    settledFee = settledFee.add(original);
                }
            }
        }
        return new BalloonComponents(BigDecimal.ZERO, BigDecimal.ZERO, settledFee, settledPenalty);
    }

    private static LoanCharge charge(Loan loan, Long id) {
        return loan.getCharges().stream().filter(c -> Objects.equals(id, c.getId())).findFirst()
                .orElseThrow(() -> BalloonComponents.rule("charge.missing", "The original native charge is missing"));
    }
}
