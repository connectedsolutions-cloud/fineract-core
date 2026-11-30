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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import org.apache.fineract.accounting.glaccount.domain.GLAccountRepository;
import org.apache.fineract.infrastructure.security.datascope.DataScopeService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.portfolio.client.domain.Client;
import org.apache.fineract.portfolio.delinquency.helper.DelinquencyEffectivePauseHelper;
import org.apache.fineract.portfolio.delinquency.service.DelinquencyReadPlatformService;
import org.apache.fineract.portfolio.delinquency.service.DelinquencyWritePlatformServiceHelper;
import org.apache.fineract.portfolio.delinquency.service.LoanDelinquencyDomainService;
import org.apache.fineract.portfolio.loanaccount.balloon.repository.BalloonProductConfigurationRepository;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepository;
import org.apache.fineract.portfolio.loanaccount.domain.balloon.LoanBalloonOperation;
import org.apache.fineract.portfolio.loanaccount.domain.balloon.LoanBalloonOperationRepository;
import org.apache.fineract.portfolio.loanaccount.exception.LoanNotFoundException;
import org.apache.fineract.portfolio.loanaccount.service.LoanBalanceService;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class LoanBalloonServiceTest {

    @Mock
    LoanRepository loans;
    @Mock
    LoanBalloonOperationRepository operations;
    @Mock
    BalloonProductConfigurationRepository configurations;
    @Mock
    GLAccountRepository accounts;
    @Mock
    PlatformSecurityContext security;
    @Mock
    DataScopeService scope;
    @Mock
    LoanBalanceService balances;
    @Mock
    org.apache.fineract.portfolio.loanaccount.service.LoanArrearsAgingService arrears;
    @Mock
    LoanDelinquencyDomainService delinquency;
    @Mock
    DelinquencyReadPlatformService delinquencyRead;
    @Mock
    DelinquencyEffectivePauseHelper pauses;
    @Mock
    DelinquencyWritePlatformServiceHelper classification;
    @Mock
    LoanBalloonAccounting accounting;
    @InjectMocks
    LoanBalloonService service;
    private Loan loan;
    private LoanBalloonOperation event;

    @BeforeEach
    void setup() {
        loan = mock(Loan.class);
        when(loan.getId()).thenReturn(42L);
        when(loan.getClientId()).thenReturn(7L);
        var client = mock(Client.class);
        var office = mock(Office.class);
        when(client.getOffice()).thenReturn(office);
        when(office.getId()).thenReturn(1L);
        when(loan.getClient()).thenReturn(client);
        when(loans.findAllByIdForRefinancingUpdate(List.of(42L))).thenReturn(List.of(loan));
        when(loans.findById(42L)).thenReturn(Optional.of(loan));
        when(scope.canAccessLoan(any(), any(), any(), any(), any(), any(), any())).thenReturn(true);
        var user = mock(AppUser.class);
        when(user.getId()).thenReturn(10L);
        when(security.authenticatedUser()).thenReturn(user);
        event = new LoanBalloonOperation();
        event.setId(9L);
        event.setLoan(loan);
        event.setStatus("SUBMITTED");
        event.setPreparedBy(10L);
        when(operations.findById(9L)).thenReturn(Optional.of(event));
    }

    @Test
    void permittedPreparerReachesExecutionGuardsForOwnProposal() {
        when(operations.findByIdempotencyKey("key")).thenReturn(Optional.of(event));
        var error = assertThrows(org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException.class,
                () -> service.validate(42L, 9L, new LoanBalloonService.Validation("quote", "key")));
        assertEquals("This execution key has already been used", error.getMessage());
        verify(security.authenticatedUser()).validateHasPermissionTo("VALIDATE_LOAN_BALLOON");
        verify(operations).findByIdempotencyKey("key");
        verifyNoInteractions(accounting, balances, classification, arrears);
    }

    @Test
    void validationPermissionIsRequiredBeforeReadingOrChangingFinancialState() {
        var user = security.authenticatedUser();
        doThrow(new SecurityException("Validation denied")).when(user)
                .validateHasPermissionTo("VALIDATE_LOAN_BALLOON");
        assertThrows(SecurityException.class,
                () -> service.validate(42L, 9L, new LoanBalloonService.Validation("quote", "key")));
        verifyNoInteractions(loans, operations, accounting, balances, classification, arrears);
    }

    @Test void inaccessibleKnownLoanIdIsHiddenBeforeAnyProposalRead() {
        when(scope.canAccessLoan(any(), any(), any(), any(), any(), any(), any())).thenReturn(false);
        assertThrows(LoanNotFoundException.class, () -> service.read(42L));
        verifyNoInteractions(operations, accounting);
    }

    @Test
    void proposalCannotBeReboundToAnotherSourceLoan() {
        var other = mock(Loan.class);
        when(other.getId()).thenReturn(43L);
        event.setLoan(other);
        assertThrows(LoanNotFoundException.class, () -> service.validate(42L, 9L, new LoanBalloonService.Validation("quote", "key")));
        verifyNoInteractions(accounting, balances);
    }

    @Test
    void executionRequiresAnExplicitIdempotencyKey() {
        event.setPreparedBy(11L);
        assertThrows(RuntimeException.class, () -> service.validate(42L, 9L, new LoanBalloonService.Validation("quote", "")));
        verifyNoInteractions(accounting, balances);
    }

    @Test
    void cancellationCannotChangeAnExecutedFinancialOperation() {
        event.setStatus("EXECUTED");
        assertThrows(RuntimeException.class, () -> service.cancel(42L, 9L, false));
        verifyNoInteractions(accounting, balances);
    }

    @Test
    void activationCannotUseAnUnlimitedExtension() {
        assertThrows(RuntimeException.class, () -> service.configure(2L, new LoanBalloonService.Configuration(99L, 0, true, null)));
        verifyNoInteractions(accounts);
        verify(configurations, never()).saveAndFlush(any());
    }
}
