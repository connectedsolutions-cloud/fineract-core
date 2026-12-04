/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.fineract.portfolio.loanaccount.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Set;
import org.apache.fineract.portfolio.charge.domain.ChargeCalculationType;
import org.apache.fineract.portfolio.charge.domain.ChargeTimeType;
import org.apache.fineract.portfolio.delinquency.service.DelinquencyReadPlatformService;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanCharge;
import org.apache.fineract.portfolio.loanaccount.domain.LoanLifecycleStateMachine;
import org.apache.fineract.portfolio.loanaccount.serialization.LoanChargeValidator;
import org.junit.jupiter.api.Test;

class LoanChargeServiceNetDependencyTest {

    private static final LocalDate DATE = LocalDate.of(2026, 12, 4);

    private final AvailableToDisburseNet net = new AvailableToDisburseNet();
    private final LoanChargeService charges = new LoanChargeService(mock(LoanChargeValidator.class),
            mock(LoanTransactionProcessingService.class), mock(LoanLifecycleStateMachine.class), mock(LoanBalanceService.class),
            mock(DelinquencyReadPlatformService.class), net);

    @Test
    void cashierFeeStaysOutOfTheDueAtDisbursementSumAndIsWithheldByTheDelegatedNet() {
        final Loan loan = unpreparedLoan();
        final LoanCharge cashierFee = charge(ChargeTimeType.AVAILABLE_AT_CASHIER, false, "17.50");
        when(loan.getActiveCharges()).thenReturn(Set.of(cashierFee));

        assertEquals(BigDecimal.ZERO, charges.deriveSumTotalChargesDueAtDisbursementForNetDisbursal(loan, DATE));
        assertEquals(new BigDecimal("17.50"), charges.deriveAvailableToDisburseChargesForNetDisbursal(loan, DATE));
        assertEquals(new BigDecimal("482.50"), charges.netAfterAvailableToDisburseCharges(new BigDecimal("500.00"), loan, DATE));
        assertEquals(new BigDecimal("17.50"), charges.chargeTaxCalculator(loan, cashierFee, DATE).getChargeBaseAmount());
        assertEquals(BigDecimal.ZERO, charges.chargeTaxCalculator(loan, cashierFee, DATE).getTaxAmount());
    }

    @Test
    void dueAtDisbursementFeeStaysInTheOriginalSumAndIsNotWithheldAgain() {
        final Loan loan = unpreparedLoan();
        final LoanCharge disbursementFee = charge(ChargeTimeType.DISBURSEMENT, true, "10.00");
        when(loan.getActiveCharges()).thenReturn(Set.of(disbursementFee));
        final ChargeCalculationType calculation = mock(ChargeCalculationType.class);
        when(disbursementFee.getChargeCalculation()).thenReturn(calculation);
        when(calculation.isPercentageOfAmountReduceDisbursal()).thenReturn(false);

        assertEquals(new BigDecimal("10.00"), charges.deriveSumTotalChargesDueAtDisbursementForNetDisbursal(loan, DATE));
        assertEquals(BigDecimal.ZERO, charges.deriveAvailableToDisburseChargesForNetDisbursal(loan, DATE));
        assertEquals(new BigDecimal("500.00"), charges.netAfterAvailableToDisburseCharges(new BigDecimal("500.00"), loan, DATE));
    }

    private static Loan unpreparedLoan() {
        final Loan loan = mock(Loan.class);
        when(loan.isProgressiveSchedule()).thenReturn(false);
        when(loan.isComitePreProcessed()).thenReturn(false);
        return loan;
    }

    private static LoanCharge charge(final ChargeTimeType time, final boolean dueAtDisbursement, final String amount) {
        final LoanCharge charge = mock(LoanCharge.class);
        when(charge.getChargeTimeType()).thenReturn(time);
        when(charge.isDueAtDisbursement()).thenReturn(dueAtDisbursement);
        when(charge.isWaived()).thenReturn(false);
        when(charge.isFullyPaid()).thenReturn(false);
        when(charge.amount()).thenReturn(new BigDecimal(amount));
        return charge;
    }
}
