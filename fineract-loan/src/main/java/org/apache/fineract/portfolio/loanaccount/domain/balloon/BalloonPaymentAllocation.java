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

import java.util.List;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionToRepaymentScheduleMapping;

public final class BalloonPaymentAllocation {

    private BalloonPaymentAllocation() {}

    public static Money allocate(LoanTransaction transaction, MonetaryCurrency currency, List<LoanRepaymentScheduleInstallment> schedule) {
        Long target = transaction.getBalloonPaymentOperationId();
        var balloon = schedule.stream().filter(p -> target.equals(p.getBalloonOperationId())).findFirst()
                .orElseThrow(() -> BalloonComponents.rule("payment.target.invalid", "The balloon does not belong to this loan"));
        if (!transaction.isRepayment() || transaction.getTransactionDate().isBefore(balloon.getBalloonEffectiveDate())) {
            throw BalloonComponents.rule("payment.date.invalid", "A balloon requires an actual repayment on or after its creation date");
        }
        boolean early = transaction.getTransactionDate().isBefore(balloon.getDueDate());
        if (early && schedule.stream().anyMatch(p -> p.getBalloonOperationId() == null
                && p.getDueDate().isBefore(transaction.getTransactionDate()) && p.getTotalOutstanding(currency).isGreaterThanZero())) {
            throw BalloonComponents.rule("payment.regular.arrears.first",
                    "Clear regular overdue obligations before voluntarily prepaying a balloon");
        }
        var amount = transaction.getAmount(currency);
        if (amount.isGreaterThan(balloon.getTotalOutstanding(currency))) {
            throw BalloonComponents.rule("payment.exceeds.balloon", "Payment exceeds the selected balloon's outstanding balance");
        }
        var penalty = balloon.payPenaltyChargesComponent(transaction.getTransactionDate(), amount);
        var fee = balloon.payFeeChargesComponent(transaction.getTransactionDate(), amount.minus(penalty));
        var interest = balloon.payInterestComponent(transaction.getTransactionDate(), amount.minus(penalty).minus(fee));
        var principal = balloon.payPrincipalComponent(transaction.getTransactionDate(), amount.minus(penalty).minus(fee).minus(interest));
        transaction.updateComponents(principal, interest, fee, penalty);
        transaction.updateLoanTransactionToRepaymentScheduleMappings(
                List.of(LoanTransactionToRepaymentScheduleMapping.createFrom(transaction, balloon, principal, interest, fee, penalty)));
        return amount.minus(penalty).minus(fee).minus(interest).minus(principal);
    }
}
