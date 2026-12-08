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
package org.apache.fineract.portfolio.comite.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.fineract.accounting.accountingOperations.AvailableAtCashierAccountingHelper;
import org.apache.fineract.accounting.common.AccountingConstants.FinancialActivity;
import org.apache.fineract.accounting.cutoff.AccountingCutoffPolicyService;
import org.apache.fineract.accounting.glaccount.domain.GLAccount;
import org.apache.fineract.accounting.journalentry.data.TaxPaymentDTO;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.portfolio.charge.domain.Charge;
import org.apache.fineract.portfolio.charge.domain.ChargeTimeType;
import org.apache.fineract.portfolio.comite.domain.SesionComite;
import org.apache.fineract.portfolio.loanaccount.data.ChargeTaxResult;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanCharge;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepositoryWrapper;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRepository;
import org.apache.fineract.portfolio.loanaccount.service.LoanAssembler;
import org.apache.fineract.portfolio.loanaccount.service.LoanChargeService;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProduct;
import org.apache.fineract.portfolio.paymenttype.domain.PaymentType;
import org.apache.fineract.portfolio.tax.domain.TaxComponent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ComitePreparationAccountingTest {

    private static final LocalDate DATE = LocalDate.of(2026, 12, 2);
    private final LoanAssembler assembler = mock(LoanAssembler.class);
    private final AccountingProcessorHelper accounting = mock(AccountingProcessorHelper.class);
    private final LoanChargeService charges = mock(LoanChargeService.class);
    private final LoanTransactionRepository transactions = mock(LoanTransactionRepository.class);
    private final LoanRepositoryWrapper loans = mock(LoanRepositoryWrapper.class);
    private final AvailableAtCashierAccountingHelper cashier = mock(AvailableAtCashierAccountingHelper.class);
    private final AccountingCutoffPolicyService cutoff = mock(AccountingCutoffPolicyService.class);
    private final LoanCommitteeFundingService funding = mock(LoanCommitteeFundingService.class);
    private final Loan loan = mock(Loan.class);
    private final LoanCharge charge = mock(LoanCharge.class);
    private final Charge definition = mock(Charge.class);
    private final GLAccount income = mock(GLAccount.class);
    private final Office office = mock(Office.class);
    private final SesionComite session = mock(SesionComite.class);
    private final List<BigDecimal> debits = new ArrayList<>();
    private final List<BigDecimal> credits = new ArrayList<>();

    @BeforeEach
    void setup() {
        ThreadLocalContextUtil.setBusinessDates(new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, DATE)));
        when(session.getId()).thenReturn(17L);
        when(assembler.assembleFrom(540L)).thenReturn(loan);
        PaymentType cash = mock(PaymentType.class);
        when(cash.getIsCashPayment()).thenReturn(true);
        when(cash.getId()).thenReturn(4L);
        when(loan.getDisbursalMethodPaymentType()).thenReturn(cash);
        when(loan.getId()).thenReturn(540L);
        when(loan.getAccountNumber()).thenReturn("000000540");
        when(loan.getOffice()).thenReturn(office);
        when(loan.getCurrencyCode()).thenReturn("USD");
        when(loan.getDimensions()).thenReturn("{office:1}");
        LoanProduct product = mock(LoanProduct.class);
        when(product.getId()).thenReturn(1L);
        when(loan.getLoanProduct()).thenReturn(product);
        when(loan.getActiveCharges()).thenReturn(Set.of(charge));
        when(charge.getId()).thenReturn(881L);
        when(charge.getChargeTimeType()).thenReturn(ChargeTimeType.AVAILABLE_AT_CASHIER);
        when(charge.getCharge()).thenReturn(definition);
        when(definition.getCreditAccount()).thenReturn(income);
        when(cutoff.shouldGenerateAccounting(DATE)).thenReturn(true);
        AtomicLong ids = new AtomicLong(100);
        doAnswer(inv -> {
            LoanTransaction tx = inv.getArgument(0);
            tx.setId(ids.incrementAndGet());
            return tx;
        }).when(transactions).saveAndFlush(any(LoanTransaction.class));
        LoanTransaction applied = mock(LoanTransaction.class);
        when(applied.getId()).thenReturn(102L);
        when(charges.handleChargeAppliedTransaction(eq(loan), eq(charge), eq(DATE), any(LoanTransaction.class))).thenReturn(applied);
        doAnswer(inv -> {
            debits.add(inv.getArgument(8));
            return null;
        }).when(accounting).createDebitJournalEntryForLoan(eq(office), eq("USD"), anyInt(), eq(1L), eq(4L), eq(540L), anyString(), eq(DATE),
                any(BigDecimal.class), eq("{office:1}"));
        doAnswer(inv -> {
            credits.add(inv.getArgument(8));
            return null;
        }).when(accounting).createCreditJournalEntryForLoan(eq(office), eq("USD"), eq(FinancialActivity.DISBURSEMENTS_PAYABLE.getValue()),
                eq(1L), eq(4L), eq(540L), anyString(), eq(DATE), any(BigDecimal.class), eq("{office:1}"));
        doAnswer(inv -> {
            credits.add(inv.getArgument(5));
            return null;
        }).when(accounting).createCreditJournalEntryForLoan(eq(office), eq("USD"), eq(540L), anyString(), eq(DATE), any(BigDecimal.class),
                eq(income), eq("{office:1}"));
        doAnswer(inv -> {
            List<TaxPaymentDTO> taxes = inv.getArgument(7);
            taxes.forEach(t -> credits.add(t.getAmount()));
            return null;
        }).when(accounting).createJournalEntriesForLoanChargeTax(eq(office), eq("USD"), eq(1L), eq(540L), eq(4L), anyString(), eq(DATE),
                anyList(), eq("{office:1}"));
    }

    @AfterEach
    void cleanup() {
        ThreadLocalContextUtil.reset();
    }

    @ParameterizedTest
    @CsvSource({"500,17.50,2.28,480.22", "700,24.50,3.18,672.32"})
    void aggregatePreparationBalancesEvenWhenChargeDebitAlsoMapsToIncome(String principal, String fee, String tax, String net) {
        // Reproduce the observed shared charge mapping; it must not supply an additional committee debit.
        when(definition.getDebitAccount()).thenReturn(income);
        prepareAmounts(principal, fee, tax);
        process();
        assertEquals(0, sum(debits).compareTo(new BigDecimal(principal)));
        assertEquals(0, sum(debits).compareTo(sum(credits)));
        assertEquals(1, debits.size());
        assertEquals(3, credits.size());
        verify(accounting).createCreditJournalEntryForLoan(office, "USD", 540L, "101", DATE, new BigDecimal(fee), income, "{office:1}");
        verify(definition, never()).getDebitAccount();
        verify(loan).setNetDisbursalAmount(new BigDecimal(net));
        verify(funding).capturePreparation(eq(17L), eq(loan), eq(DATE), eq(Set.of(101L, 102L, 103L)), any());
    }

    @Test
    void missingIncomeMappingRejectsBeforeCreatingTransactionsOrJournals() {
        when(definition.getCreditAccount()).thenReturn(null);
        PlatformApiDataValidationException error = assertThrows(PlatformApiDataValidationException.class, this::process);
        assertTrue(error.getErrors().stream().anyMatch(e -> "error.msg.sesion.comite.apply.charge.credit.account.missing"
                .equals(e.getUserMessageGlobalisationCode())));
        verifyNoInteractions(accounting, transactions);
    }

    @Test
    void sourceOwnedDateDoesNotPostChargeIncomeOutsideAccountingBoundary() {
        prepareAmounts("500", "17.50", "2.28");
        when(cutoff.shouldGenerateAccounting(DATE)).thenReturn(false);
        process();
        verifyNoInteractions(accounting);
        verify(funding, never()).capturePreparation(anyLong(), any(), any(), anySet(), any());
    }

    private void prepareAmounts(String principal, String fee, String tax) {
        when(loan.getApprovedPrincipal()).thenReturn(new BigDecimal(principal));
        TaxComponent component = mock(TaxComponent.class);
        GLAccount taxAccount = mock(GLAccount.class);
        when(taxAccount.getId()).thenReturn(1518L);
        when(component.getCreditAcount()).thenReturn(taxAccount);
        when(charges.chargeTaxCalculator(loan, charge, DATE)).thenReturn(new ChargeTaxResult(new BigDecimal(fee),
                new BigDecimal(tax), new BigDecimal(fee).add(new BigDecimal(tax)), Map.of(component, new BigDecimal(tax))));
        when(charges.deriveSumTotalChargesDueAtDisbursementForNetDisbursal(loan, DATE)).thenReturn(BigDecimal.ZERO);
    }

    private void process() {
        new ProcessComiteOtorgamientoLoansServiceImpl(assembler, accounting, charges, transactions, loans, cashier, cutoff, funding)
                .process(session, List.of(540L));
    }

    private BigDecimal sum(List<BigDecimal> amounts) {
        return amounts.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
