/**
 * Licensed to the Apache Software Foundation (ASF) under one or more contributor license agreements.
 * See the NOTICE file distributed with this work for additional information regarding copyright ownership.
 * The ASF licenses this file to you under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the License is
 * distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
 */
package org.apache.fineract.portfolio.loanaccount.balloon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.anyInt;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.List;
import java.util.Optional;
import org.apache.fineract.accounting.glaccount.domain.GLAccount;
import org.apache.fineract.accounting.glaccount.domain.GLAccountRepository;
import org.apache.fineract.accounting.journalentry.domain.JournalEntryType;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.portfolio.loanaccount.data.AccountingBridgeDataDTO;
import org.apache.fineract.portfolio.loanaccount.data.AccountingBridgeLoanTransactionDTO;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRepository;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionToRepaymentScheduleMapping;
import org.apache.fineract.portfolio.loanaccount.domain.balloon.LoanBalloonOperation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class BalloonJournalRoutingTest {

    private MockedStatic<MoneyHelper> money;
    private BalloonJournalRouting routing;
    private AccountingBridgeDataDTO bridge;
    private LoanTransaction transaction;
    private GLAccount source;
    private GLAccount destination;

    @BeforeEach
    void setup() {
        money = mockStatic(MoneyHelper.class);
        money.when(MoneyHelper::getMathContext).thenReturn(new MathContext(19, RoundingMode.HALF_EVEN));
        money.when(MoneyHelper::getRoundingMode).thenReturn(RoundingMode.HALF_EVEN);
        var currency = new MonetaryCurrency("USD", 2, 0);
        var transactions = mock(LoanTransactionRepository.class);
        var accounts = mock(GLAccountRepository.class);
        var helper = mock(AccountingProcessorHelper.class);
        routing = new BalloonJournalRouting(transactions, accounts, helper);
        source = new GLAccount();
        source.setId(1L);
        destination = new GLAccount();
        destination.setId(99L);
        when(accounts.findById(99L)).thenReturn(Optional.of(destination));
        var loan = mock(Loan.class);
        when(loan.getId()).thenReturn(42L);
        when(loan.productId()).thenReturn(2L);
        when(loan.getCurrency()).thenReturn(currency);
        var event = new LoanBalloonOperation();
        event.setId(7L);
        event.setReceivableAccountId(99L);
        when(loan.getBalloonOperations()).thenReturn(List.of(event));
        transaction = mock(LoanTransaction.class);
        when(transaction.isRepayment()).thenReturn(true);
        when(transaction.getLoan()).thenReturn(loan);
        var period = mock(LoanRepaymentScheduleInstallment.class);
        when(period.getBalloonOperationId()).thenReturn(7L);
        var mapping = LoanTransactionToRepaymentScheduleMapping.createFrom(transaction, period, Money.of(currency, new BigDecimal("30")),
                Money.of(currency, new BigDecimal("10")), Money.zero(currency), Money.zero(currency));
        when(transaction.getLoanTransactionToRepaymentScheduleMappings()).thenReturn(java.util.Set.of(mapping));
        when(transactions.findById(44L)).thenReturn(Optional.of(transaction));
        when(helper.getLinkedGLAccountForLoan(eq(42L), eq(2L), anyInt(), isNull())).thenReturn(source);
        var data = mock(AccountingBridgeLoanTransactionDTO.class);
        when(data.getId()).thenReturn(44L);
        bridge = mock(AccountingBridgeDataDTO.class);
        when(bridge.getNewLoanTransactions()).thenReturn(List.of(data));
    }

    @AfterEach
    void cleanup() {
        money.close();
    }

    @Test
    void mixedRegularAndBalloonCreditIsSplitExactlyOnceEvenWhenComponentsShareSourceGl() {
        try (var scope = routing.open(bridge)) {
            var first = BalloonJournalRouting.split(44L, source, JournalEntryType.CREDIT, new BigDecimal("25"));
            assertEquals(destination, first.getFirst().account());
            assertEquals(0, new BigDecimal("25").compareTo(first.getFirst().amount()));
            var second = BalloonJournalRouting.split(44L, source, JournalEntryType.CREDIT, new BigDecimal("25"));
            assertEquals(0, new BigDecimal("15").compareTo(second.stream().filter(p -> p.account() == destination)
                    .map(BalloonJournalRouting.Split::amount).reduce(BigDecimal.ZERO, BigDecimal::add)));
            assertEquals(0, new BigDecimal("10").compareTo(second.stream().filter(p -> p.account() == source)
                    .map(BalloonJournalRouting.Split::amount).reduce(BigDecimal.ZERO, BigDecimal::add)));
            scope.complete();
        }
        assertEquals(source, BalloonJournalRouting.split(44L, source, JournalEntryType.CREDIT, BigDecimal.ONE).getFirst().account());
    }

    @Test
    void unconsumedAllocationFailsTheFinancialEventAndScopeStillCleansUp() {
        try (var scope = routing.open(bridge)) {
            BalloonJournalRouting.split(44L, source, JournalEntryType.CREDIT, BigDecimal.ONE);
            assertThrows(RuntimeException.class, scope::complete);
        }
        assertEquals(source, BalloonJournalRouting.split(44L, source, JournalEntryType.CREDIT, BigDecimal.ONE).getFirst().account());
    }

    @Test void repaymentUndoRoutesTheExactCounterDebitWithoutChangingCashCredit() {
        when(transaction.isReversed()).thenReturn(true);
        try (var scope = routing.open(bridge)) {
            assertEquals(source, BalloonJournalRouting.split(44L, source, JournalEntryType.CREDIT, new BigDecimal("40")).getFirst().account());
            var reversed = BalloonJournalRouting.split(44L, source, JournalEntryType.DEBIT, new BigDecimal("40"));
            assertTrue(reversed.stream().allMatch(p -> p.account() == destination));
            scope.complete();
        }
    }
}
