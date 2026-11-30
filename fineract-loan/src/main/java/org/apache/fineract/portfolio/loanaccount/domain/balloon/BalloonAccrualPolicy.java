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
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;

/** Contractual zero-accrual is component-specific; it never pauses whole-loan delinquency. */
public final class BalloonAccrualPolicy {

    private BalloonAccrualPolicy() {}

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
