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
package org.apache.fineract.portfolio.savings.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import org.apache.fineract.accounting.journalentry.service.JournalEntryWritePlatformService;
import org.apache.fineract.infrastructure.accountnumberformat.domain.AccountNumberFormatRepositoryWrapper;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.portfolio.account.data.AccountTransferDTO;
import org.apache.fineract.portfolio.account.service.AccountNumberGenerator;
import org.apache.fineract.portfolio.account.service.AccountTransfersWritePlatformService;
import org.apache.fineract.portfolio.calendar.domain.CalendarInstanceRepository;
import org.apache.fineract.portfolio.paymentdetail.service.CashierRoutingContext;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.apache.fineract.portfolio.savings.service.SavingsAccountDomainService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class DepositRenewalSettlementTest {

    private final SavingsAccountRepositoryWrapper repository = mock(SavingsAccountRepositoryWrapper.class);
    private final DepositAccountAssembler assembler = mock(DepositAccountAssembler.class);
    private final AccountTransfersWritePlatformService transfers = mock(AccountTransfersWritePlatformService.class);
    private final ConfigurationDomainService configuration = mock(ConfigurationDomainService.class);
    private final FixedDepositAccount source = mock(FixedDepositAccount.class);
    private final FixedDepositAccount replacement = mock(FixedDepositAccount.class);
    private final SavingsAccount destination = mock(SavingsAccount.class);
    private final JsonCommand command = mock(JsonCommand.class);
    private final LocalDate date = LocalDate.of(2026, 12, 6);
    private DepositAccountDomainServiceJpa service;

    @BeforeEach
    void setUp() {
        service = spy(new DepositAccountDomainServiceJpa(repository, mock(JournalEntryWritePlatformService.class),
                mock(AccountNumberGenerator.class), assembler, mock(SavingsAccountDomainService.class), transfers, configuration,
                mock(AccountNumberFormatRepositoryWrapper.class), mock(CalendarInstanceRepository.class)));
        when(source.savingsProduct()).thenReturn(mock(SavingsProduct.class));
        when(source.getDepositAmount()).thenReturn(new BigDecimal("10000.00"));
        when(source.getAccountBalance()).thenReturn(new BigDecimal("10179.26"));
        when(source.reInvest(any())).thenReturn(replacement);
        when(replacement.getAccountNumber()).thenReturn("replacement");
        when(command.extractLocale()).thenReturn(Locale.ENGLISH);
        when(command.dateFormat()).thenReturn("yyyy-MM-dd");
        when(command.localDateValueOfParameterNamed("closedOnDate")).thenReturn(date);
        when(command.longValueOfParameterNamed("toSavingsAccountId")).thenReturn(22L);
        when(assembler.assembleFrom(22L, DepositAccountType.SAVINGS_DEPOSIT)).thenReturn(destination);
        when(source.clientId()).thenReturn(7L);
        when(destination.clientId()).thenReturn(7L);
        when(source.getCurrency()).thenReturn(new MonetaryCurrency("USD", 2, 1));
        when(destination.getCurrency()).thenReturn(new MonetaryCurrency("USD", 2, 1));
        when(destination.isActive()).thenReturn(true);
        SavingsAccountTransaction withdrawal = mock(SavingsAccountTransaction.class);
        when(withdrawal.isWithdrawal()).thenReturn(true);
        SavingsAccountTransaction earlier = mock(SavingsAccountTransaction.class);
        when(source.getTransactions()).thenReturn(List.of(earlier, withdrawal));
        doAnswer(invocation -> {
            assertEquals(true, CashierRoutingContext.isInternalSettlement());
            return withdrawal;
        }).when(service).handleWithdrawal(eq(source), any(), eq(date), any(), any(), eq(false), eq(false));
    }

    @Test
    void manualPrincipalOnlyRetainsPrincipalAndTransfersNetResidual() {
        when(command.integerValueOfParameterNamed("onAccountClosureId")).thenReturn(400);
        service.handleFDAccountClosure(source, null, null, command, new HashMap<>());
        verify(source).reInvest(new BigDecimal("10000.00"));
        verify(service).handleWithdrawal(eq(source), any(), eq(date), eq(new BigDecimal("10000.00")), any(), eq(false), eq(false));
        verifyResidual();
    }

    @Test
    void automaticPrincipalOnlyTransfersResidualBeforeClosing() {
        service.handleFDAccountMaturityClosure(source, null, null, DateTimeFormatter.ISO_LOCAL_DATE, date, 400, 22L, "maturity",
                new HashMap<>(), true);
        verify(source).reInvest(new BigDecimal("10000.00"));
        verifyResidual();
        verify(source).updateClosedStatus();
    }

    @Test
    void fullNetRenewalCreatesNoResidualTransfer() {
        service.handleFDAccountMaturityClosure(source, null, null, DateTimeFormatter.ISO_LOCAL_DATE, date, 300, null, "maturity",
                new HashMap<>(), true);
        verify(source).reInvest(new BigDecimal("10179.26"));
        verifyNoInteractions(transfers);
    }

    @Test
    void missingResidualDestinationRejectsRatherThanClosingWithLostMoney() {
        assertThrows(GeneralPlatformDomainRuleException.class, () -> service.handleFDAccountMaturityClosure(source, null, null,
                DateTimeFormatter.ISO_LOCAL_DATE, date, 400, null, "maturity", new HashMap<>(), true));
        verify(source, never()).updateClosedStatus();
    }

    @Test
    void residualDestinationMustBeSameClient() {
        when(destination.clientId()).thenReturn(8L);
        assertThrows(GeneralPlatformDomainRuleException.class, () -> service.handleFDAccountMaturityClosure(source, null, null,
                DateTimeFormatter.ISO_LOCAL_DATE, date, 400, 22L, "maturity", new HashMap<>(), true));
        verifyNoInteractions(transfers);
        verify(source, never()).updateClosedStatus();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = { 300, 400 })
    void recurringRenewalFundsExactlyOnceAndOnlyResidualUsesPayoutMethod(int instruction) {
        RecurringDepositAccount recurring = mock(RecurringDepositAccount.class);
        RecurringDepositAccount renewed = mock(RecurringDepositAccount.class);
        SavingsProduct product = mock(SavingsProduct.class);
        org.apache.fineract.portfolio.paymentdetail.domain.PaymentDetail payout = mock(
                org.apache.fineract.portfolio.paymentdetail.domain.PaymentDetail.class);
        org.apache.fineract.portfolio.calendar.domain.CalendarInstanceRepository calendars = mock(
                org.apache.fineract.portfolio.calendar.domain.CalendarInstanceRepository.class);
        org.apache.fineract.portfolio.calendar.domain.CalendarInstance parent = mock(
                org.apache.fineract.portfolio.calendar.domain.CalendarInstance.class);
        org.apache.fineract.portfolio.calendar.domain.Calendar calendar = mock(
                org.apache.fineract.portfolio.calendar.domain.Calendar.class);
        when(parent.getCalendar()).thenReturn(calendar);
        when(calendar.getRecurrence()).thenReturn("FREQ=DAILY;INTERVAL=60");
        when(calendars.findByEntityIdAndEntityTypeIdAndCalendarTypeId(any(), any(), any())).thenReturn(parent);
        when(recurring.getCurrency()).thenReturn(new MonetaryCurrency("USD", 2, 1));
        when(recurring.isCalendarInherited()).thenReturn(true);
        when(recurring.getAccountBalance()).thenReturn(new BigDecimal("10179.26"));
        when(recurring.getDepositAmount()).thenReturn(new BigDecimal("10000.00"));
        when(recurring.savingsProduct()).thenReturn(product);
        when(renewed.savingsProduct()).thenReturn(product);
        when(recurring.reInvest(any())).thenReturn(renewed);
        when(renewed.getAccountNumber()).thenReturn("renewed");
        when(command.integerValueOfParameterNamed("onAccountClosureId")).thenReturn(instruction);
        DepositAccountDomainServiceJpa rdService = spy(
                new DepositAccountDomainServiceJpa(repository, mock(JournalEntryWritePlatformService.class),
                        mock(AccountNumberGenerator.class), assembler, mock(SavingsAccountDomainService.class), transfers, configuration,
                        mock(AccountNumberFormatRepositoryWrapper.class), calendars));
        BigDecimal retained = new BigDecimal(instruction == 300 ? "10179.26" : "10000.00");
        SavingsAccountTransaction transaction = mock(SavingsAccountTransaction.class);
        doAnswer(invocation -> {
            boolean internal = ((BigDecimal) invocation.getArgument(3)).compareTo(retained) == 0;
            assertEquals(internal, CashierRoutingContext.isInternalSettlement());
            return transaction;
        }).when(rdService).handleWithdrawal(eq(recurring), any(), eq(date), any(), any(), eq(false), eq(false));
        doAnswer(invocation -> {
            assertEquals(true, CashierRoutingContext.isInternalSettlement());
            return transaction;
        }).when(rdService).handleRDDeposit(eq(renewed), any(), eq(date), any(), any(), eq(false));
        rdService.handleRDAccountClosure(recurring, payout, null, command, new HashMap<>());
        verify(rdService, times(1)).handleRDDeposit(eq(renewed), any(), eq(date), eq(retained), any(), eq(false));
        verify(renewed, never()).processAccountUponActivation(any(), anyBoolean(), any());
        if (instruction == 400) {
            verify(rdService).handleWithdrawal(eq(recurring), any(), eq(date), eq(new BigDecimal("179.26")), eq(payout), eq(false),
                    eq(false));
        } else {
            verify(rdService, times(1)).handleWithdrawal(eq(recurring), any(), eq(date), any(), any(), eq(false), eq(false));
        }
    }

    private void verifyResidual() {
        ArgumentCaptor<AccountTransferDTO> transfer = ArgumentCaptor.forClass(AccountTransferDTO.class);
        verify(transfers).transferFunds(transfer.capture());
        assertEquals(new BigDecimal("179.26"), transfer.getValue().getTransactionAmount());
        assertEquals(source, transfer.getValue().getFromSavingsAccount());
        assertEquals(destination, transfer.getValue().getToSavingsAccount());
    }
}
