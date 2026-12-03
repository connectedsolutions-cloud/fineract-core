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
import static org.mockito.Mockito.*;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.accounting.accountingOperations.AvailableAtCashierAccountingHelper;
import org.apache.fineract.accounting.cutoff.AccountingCutoffPolicyService;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.portfolio.comite.domain.SesionComite;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepositoryWrapper;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRepository;
import org.apache.fineract.portfolio.loanaccount.service.LoanAssembler;
import org.apache.fineract.portfolio.loanaccount.service.LoanChargeService;
import org.apache.fineract.portfolio.loanaccount.service.LoanJournalEntryPoster;
import org.apache.fineract.portfolio.paymenttype.domain.PaymentType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ComiteMissingDisbursalMethodTest {

    @BeforeEach
    void setBusinessDate() {
        ThreadLocalContextUtil.setBusinessDates(new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, LocalDate.of(2026, 12, 2))));
    }

    @AfterEach
    void clearContext() {
        ThreadLocalContextUtil.reset();
    }

    @Test
    void missingMethodCannotBeSilentlyReportedAsPrepared() {
        Loan loan = mock(Loan.class);
        when(loan.getAccountNumber()).thenReturn("000000530");
        PlatformApiDataValidationException error = assertThrows(PlatformApiDataValidationException.class, () -> process(loan));
        assertTrue(error.getErrors().stream()
                .anyMatch(e -> ComiteApplyFailures.DISBURSAL_METHOD_MISSING.equals(e.getUserMessageGlobalisationCode())));
        assertTrue(error.getDefaultUserMessage().contains("000000530"));
        assertTrue(error.getDefaultUserMessage().contains("Nothing in this session was saved"));
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 5, 6, 7, 8})
    void explicitNonCashStillUsesItsSeparateForwardFlow(Long methodId) {
        Loan loan = mock(Loan.class);
        PaymentType bank = mock(PaymentType.class);
        when(bank.getId()).thenReturn(methodId);
        when(loan.getDisbursalMethodPaymentType()).thenReturn(bank);
        when(bank.getIsCashPayment()).thenReturn(false);
        assertDoesNotThrow(() -> process(loan));
    }

    @Test
    void refinancingKeepsItsIndependentProcessing() {
        Loan loan = mock(Loan.class);
        when(loan.isTopup()).thenReturn(true);
        assertDoesNotThrow(() -> process(loan));
    }

    private void process(Loan loan) {
        LoanAssembler assembler = mock(LoanAssembler.class);
        when(assembler.assembleFrom(530L)).thenReturn(loan);
        SesionComite session = mock(SesionComite.class);
        when(session.getId()).thenReturn(16L);
        AccountingProcessorHelper accounting = mock(AccountingProcessorHelper.class);
        LoanChargeService charges = mock(LoanChargeService.class);
        LoanTransactionRepository transactions = mock(LoanTransactionRepository.class);
        LoanJournalEntryPoster journals = mock(LoanJournalEntryPoster.class);
        LoanRepositoryWrapper loans = mock(LoanRepositoryWrapper.class);
        AvailableAtCashierAccountingHelper cashier = mock(AvailableAtCashierAccountingHelper.class);
        LoanCommitteeFundingService funding = mock(LoanCommitteeFundingService.class);
        try {
            new ProcessComiteOtorgamientoLoansServiceImpl(assembler, accounting, charges, transactions, journals, loans, cashier,
                    mock(AccountingCutoffPolicyService.class), funding).process(session, List.of(530L));
        } finally {
            verifyNoInteractions(accounting, charges, transactions, journals, loans, cashier, funding);
        }
    }
}
