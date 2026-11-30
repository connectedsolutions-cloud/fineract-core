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
import java.math.RoundingMode;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;

/** Economic origin is preserved even when all four portions share one CxC GL. */
public record BalloonComponents(BigDecimal principal, BigDecimal interest, BigDecimal fee, BigDecimal penalty) {

    public static final BalloonComponents ZERO = new BalloonComponents(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);

    public BalloonComponents {
        principal = amount(principal);
        interest = amount(interest);
        fee = amount(fee);
        penalty = amount(penalty);
    }

    private static BigDecimal amount(BigDecimal value) {
        if (value == null) {
            return BigDecimal.ZERO;
        }
        if (value.signum() < 0) {
            throw rule("negative.amount", "Balloon component amounts cannot be negative");
        }
        return value;
    }

    public BalloonComponents atScale(int scale) {
        try {
            return new BalloonComponents(principal.setScale(scale, RoundingMode.UNNECESSARY),
                    interest.setScale(scale, RoundingMode.UNNECESSARY), fee.setScale(scale, RoundingMode.UNNECESSARY),
                    penalty.setScale(scale, RoundingMode.UNNECESSARY));
        } catch (ArithmeticException e) {
            throw rule("currency.precision", "Balloon amounts must use the loan currency precision", e);
        }
    }

    public BigDecimal total() {
        return principal.add(interest).add(fee).add(penalty);
    }

    public BalloonComponents add(BalloonComponents other) {
        return new BalloonComponents(principal.add(other.principal), interest.add(other.interest), fee.add(other.fee),
                penalty.add(other.penalty));
    }

    public BalloonComponents subtract(BalloonComponents other) {
        return new BalloonComponents(principal.subtract(other.principal), interest.subtract(other.interest), fee.subtract(other.fee),
                penalty.subtract(other.penalty));
    }

    public BalloonComponents min(BalloonComponents other) {
        return new BalloonComponents(principal.min(other.principal), interest.min(other.interest), fee.min(other.fee),
                penalty.min(other.penalty));
    }

    public static BalloonComponents outstanding(LoanRepaymentScheduleInstallment period, MonetaryCurrency currency) {
        return new BalloonComponents(period.getPrincipalOutstanding(currency).getAmount(),
                period.getInterestOutstanding(currency).getAmount(), period.getFeeChargesOutstanding(currency).getAmount(),
                period.getPenaltyChargesOutstanding(currency).getAmount());
    }

    public static BalloonComponents recognizedOutstanding(LoanRepaymentScheduleInstallment period, MonetaryCurrency currency) {
        var outstanding = outstanding(period, currency);
        return new BalloonComponents(outstanding.principal(),
                outstanding.interest()
                        .min(remainingRecognized(recognizedInterest(period), period.getInterestPaid(), period.getInterestWaived(),
                                period.getInterestWrittenOff())),
                outstanding.fee()
                        .min(remainingRecognized(period.getFeeAccrued(), period.getFeeChargesPaid(), period.getFeeChargesWaived(),
                                period.getFeeChargesWrittenOff())),
                outstanding.penalty().min(remainingRecognized(period.getPenaltyAccrued(), period.getPenaltyChargesPaid(),
                        period.getPenaltyChargesWaived(), period.getPenaltyChargesWrittenOff())));
    }

    /** The reconciled opening is source-owned; the accrual counter contains only post-handoff recognition. */
    static boolean hasSourceOpening(LoanRepaymentScheduleInstallment period) {
        return period.isMigrationMetricBaseline() && period.getMigrationInterestForecast() != null;
    }

    private static BigDecimal recognizedInterest(LoanRepaymentScheduleInstallment period) {
        if (!hasSourceOpening(period)) {
            return zero(period.getInterestAccrued());
        }
        BigDecimal nativeInterest = zero(period.getPostDueInterestCharged());
        BigDecimal opening = zero(period.getInterestCharged()).subtract(nativeInterest).max(BigDecimal.ZERO);
        return opening.add(zero(period.getInterestAccrued()).min(nativeInterest));
    }

    static BigDecimal nativeInterestMoved(LoanRepaymentScheduleInstallment period, BigDecimal moved) {
        return hasSourceOpening(period) ? moved.min(zero(period.getInterestAccrued())).min(zero(period.getPostDueInterestCharged()))
                : moved;
    }

    private static BigDecimal remainingRecognized(BigDecimal accrued, BigDecimal paid, BigDecimal waived, BigDecimal writtenOff) {
        return zero(accrued).subtract(zero(paid)).subtract(zero(waived)).subtract(zero(writtenOff)).max(BigDecimal.ZERO);
    }

    private static BigDecimal zero(BigDecimal amount) {
        return amount == null ? BigDecimal.ZERO : amount;
    }

    public static BalloonComponents charged(LoanRepaymentScheduleInstallment period) {
        return new BalloonComponents(period.getPrincipal(), period.getInterestCharged(), period.getFeeChargesCharged(),
                period.getPenaltyCharges());
    }

    public static GeneralPlatformDomainRuleException rule(String code, String message) {
        return new GeneralPlatformDomainRuleException("error.msg.loan.balloon." + code, message);
    }

    public static GeneralPlatformDomainRuleException rule(String code, String message, Throwable cause) {
        var error = rule(code, message);
        error.initCause(cause);
        return error;
    }

}
