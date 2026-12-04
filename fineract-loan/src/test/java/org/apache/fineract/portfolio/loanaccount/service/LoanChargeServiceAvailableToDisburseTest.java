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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import org.apache.fineract.portfolio.charge.domain.ChargeTimeType;
import org.apache.fineract.portfolio.loanaccount.data.ChargeTaxResult;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanCharge;
import org.apache.fineract.portfolio.loanaccount.domain.RefinancingOriginationContext;
import org.junit.jupiter.api.Test;

class LoanChargeServiceAvailableToDisburseTest {

    private static final LocalDate DATE = LocalDate.of(2026, 12, 4);

    private final AvailableToDisburseNet underTest = spy(new AvailableToDisburseNet());

    @Test
    void withholdsFeeAndTaxOnAnUnpreparedLoanAndLeavesAPreparedLoanAlone() {
        final Loan transfer = unpreparedLoan();
        final LoanCharge fee = cashierFee();
        when(transfer.getActiveCharges()).thenReturn(Set.of(fee));
        doReturn(new ChargeTaxResult(new BigDecimal("17.50"), new BigDecimal("2.28"), new BigDecimal("19.78"), Map.of())).when(underTest)
                .chargeTax(eq(transfer), eq(fee), eq(DATE));

        assertEquals(new BigDecimal("19.78"), underTest.derive(transfer, DATE));
        assertEquals(new BigDecimal("480.22"), underTest.netAfter(new BigDecimal("500.00"), transfer, DATE));

        final Loan prepared = mock(Loan.class);
        when(prepared.isComitePreProcessed()).thenReturn(true);
        assertEquals(new BigDecimal("480.22"), underTest.netAfter(new BigDecimal("480.22"), prepared, DATE));
        verify(underTest, never()).chargeTax(eq(prepared), any(), any());
    }

    @Test
    void refinanceOriginationDoesNotWithholdTheFeeASecondTime() {
        final Loan loan = unpreparedLoan();
        when(loan.getId()).thenReturn(9L);
        final RefinancingOriginationContext context = RefinancingOriginationContext.open(9L);
        try {
            assertEquals(BigDecimal.ZERO, underTest.derive(loan, DATE));
        } finally {
            context.close();
        }
        verify(underTest, never()).chargeTax(any(), any(), any());
    }

    private static Loan unpreparedLoan() {
        final Loan loan = mock(Loan.class);
        when(loan.isProgressiveSchedule()).thenReturn(false);
        when(loan.isComitePreProcessed()).thenReturn(false);
        return loan;
    }

    private static LoanCharge cashierFee() {
        final LoanCharge charge = mock(LoanCharge.class);
        when(charge.isWaived()).thenReturn(false);
        when(charge.isFullyPaid()).thenReturn(false);
        when(charge.getChargeTimeType()).thenReturn(ChargeTimeType.AVAILABLE_AT_CASHIER);
        return charge;
    }
}
