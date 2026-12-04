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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.apache.fineract.accounting.cutoff.AccountingCutoffPolicyService;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.portfolio.charge.domain.Charge;
import org.apache.fineract.portfolio.charge.domain.ChargePaymentMode;
import org.apache.fineract.portfolio.charge.domain.ChargeTimeType;
import org.apache.fineract.portfolio.invoice.service.InvoiceService;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanCharge;
import org.apache.fineract.portfolio.loanaccount.domain.LoanSummary;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRepository;
import org.apache.fineract.portfolio.loanaccount.serialization.LoanChargeValidator;
import org.apache.fineract.portfolio.loanaccount.serialization.LoanDisbursementValidator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class LoanDisbursementServiceChargeDependencyTest {

    private static final MonetaryCurrency CURRENCY = new MonetaryCurrency("USD", 2, 0);
    private static final LocalDate DATE = LocalDate.of(2026, 12, 4);
    private static final MockedStatic<MoneyHelper> MONEY_HELPER = mockStatic(MoneyHelper.class);

    private final LoanChargeService charges = mock(LoanChargeService.class);
    private final LoanDisbursementService service = new LoanDisbursementService(mock(LoanChargeValidator.class),
            mock(LoanDisbursementValidator.class), charges, mock(LoanBalanceService.class), mock(LoanJournalEntryPoster.class),
            mock(LoanTransactionRepository.class), mock(AccountingProcessorHelper.class), mock(InvoiceService.class),
            mock(AccountingCutoffPolicyService.class));

    @BeforeEach
    void setBusinessDate() {
        ThreadLocalContextUtil.setBusinessDates(new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, DATE)));
    }

    @AfterEach
    void clearBusinessDate() {
        ThreadLocalContextUtil.reset();
    }

    @BeforeAll
    static void setUpMoney() {
        MONEY_HELPER.when(MoneyHelper::getRoundingMode).thenReturn(RoundingMode.HALF_EVEN);
        MONEY_HELPER.when(MoneyHelper::getMathContext).thenReturn(new MathContext(12, RoundingMode.HALF_EVEN));
    }

    @AfterAll
    static void tearDownMoney() {
        MONEY_HELPER.close();
    }

    @Test
    void unpreparedDisbursalPaysTheCashierFeeInsteadOfApplyingItAgain() {
        final Loan loan = loan(false);
        final LoanCharge fee = cashierFee();
        when(loan.getActiveCharges()).thenReturn(Set.of(fee));

        service.handleDisbursementTransaction(loan, DATE, null);

        verify(fee).markAsFullyPaid();
        verify(charges, never()).handleChargeAppliedTransaction(any(), any(), any());
    }

    @Test
    void committeePreparedDisbursalDoesNotPayTheCashierFeeAgain() {
        final Loan loan = loan(true);
        final LoanCharge fee = cashierFee();
        when(loan.getActiveCharges()).thenReturn(Set.of(fee));
        when(loan.getActualDisbursementDate()).thenReturn(DATE);
        when(loan.isNoneOrCashOrUpfrontAccrualAccountingEnabledOnLoanProduct()).thenReturn(true);

        service.handleDisbursementTransaction(loan, DATE, null);

        verify(fee, never()).markAsFullyPaid();
        verify(charges).handleChargeAppliedTransaction(loan, fee, DATE);
    }

    @Test
    void installmentFeeIsStillAppliedAndNotWithheldAtDisbursement() {
        final Loan loan = loan(false);
        final LoanCharge installment = mock(LoanCharge.class);
        final Charge definition = mock(Charge.class);
        when(definition.getChargeTimeType()).thenReturn(ChargeTimeType.INSTALMENT_FEE.getValue());
        when(installment.getCharge()).thenReturn(definition);
        when(installment.getChargeTimeType()).thenReturn(ChargeTimeType.INSTALMENT_FEE);
        when(loan.getActiveCharges()).thenReturn(Set.of(installment));
        when(loan.getActualDisbursementDate()).thenReturn(DATE);
        when(loan.isNoneOrCashOrUpfrontAccrualAccountingEnabledOnLoanProduct()).thenReturn(true);

        service.handleDisbursementTransaction(loan, DATE, null);

        verify(installment, never()).markAsFullyPaid();
        verify(charges).handleChargeAppliedTransaction(loan, installment, DATE);
    }

    private static Loan loan(final boolean committeePrepared) {
        final Loan loan = mock(Loan.class);
        final LoanSummary summary = mock(LoanSummary.class);
        when(loan.getCurrency()).thenReturn(CURRENCY);
        when(loan.getSummary()).thenReturn(summary);
        final Money noDueAtDisbursement = Money.zero(CURRENCY);
        when(summary.getTotalFeeChargesDueAtDisbursement(CURRENCY)).thenReturn(noDueAtDisbursement);
        when(loan.isComitePreProcessed()).thenReturn(committeePrepared);
        when(loan.getId()).thenReturn(546L);
        return loan;
    }

    private static LoanCharge cashierFee() {
        final LoanCharge fee = mock(LoanCharge.class);
        final Charge definition = mock(Charge.class);
        final ChargePaymentMode paymentMode = mock(ChargePaymentMode.class);
        when(definition.getChargeTimeType()).thenReturn(ChargeTimeType.AVAILABLE_AT_CASHIER.getValue());
        when(fee.getCharge()).thenReturn(definition);
        when(fee.getChargeTimeType()).thenReturn(ChargeTimeType.AVAILABLE_AT_CASHIER);
        when(fee.isWaived()).thenReturn(false);
        when(fee.isFullyPaid()).thenReturn(false);
        when(fee.getChargePaymentMode()).thenReturn(paymentMode);
        when(paymentMode.isPaymentModeAccountTransfer()).thenReturn(false);
        when(fee.amount()).thenReturn(new BigDecimal("17.50"));
        return fee;
    }
}
