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
package org.apache.fineract.organisation.teller.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepository;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class LoanCashierMovementServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final TellerManagementReadPlatformService teller = mock(TellerManagementReadPlatformService.class);
    private final LoanCashierMovementService service = new LoanCashierMovementService(jdbc,
            mock(PlatformSecurityContext.class), mock(LoanRepository.class), teller);
    private final LoanCashierMovementService.Session own = new LoanCashierMovementService.Session(4L, 7L, "Owner", 2L, "Till", 8L, true);
    private final LoanCashierMovementService.Session other = new LoanCashierMovementService.Session(5L, 9L, "Other", 2L, "Till", 10L, false);

    @Test void choosesOwnSessionEvenWithOtherSessionsInOffice() {
        assertThat(LoanCashierMovementService.select(List.of(other, own), null)).isEqualTo(own);
    }
    @Test void cannotRedirectOwnSessionToAnotherEmployee() {
        assertThatThrownBy(() -> LoanCashierMovementService.select(List.of(own, other), other.id()))
                .isInstanceOf(GeneralPlatformDomainRuleException.class);
    }
    @Test void nonCashierMustExplicitlySelectEvenOneOfficeSession() {
        assertThatThrownBy(() -> LoanCashierMovementService.select(List.of(other), null))
                .isInstanceOf(GeneralPlatformDomainRuleException.class);
        assertThat(LoanCashierMovementService.select(List.of(other), other.id())).isEqualTo(other);
    }
    @Test void noOpenSessionAllowsAnUnlinkedAction() {
        assertThat(LoanCashierMovementService.select(List.of(), null)).isNull();
    }
    @Test void staleSelectedSessionIsRejectedInsteadOfSilentlyBypassed() {
        assertThatThrownBy(() -> LoanCashierMovementService.select(List.of(), other.id()))
                .isInstanceOf(GeneralPlatformDomainRuleException.class);
        assertThatThrownBy(() -> LoanCashierMovementService.select(List.of(other), 99L))
                .isInstanceOf(GeneralPlatformDomainRuleException.class);
    }
    @Test void ambiguousOwnSessionsRequireSelection() {
        var second = new LoanCashierMovementService.Session(6L, 7L, "Owner", 3L, "Second", 8L, true);
        assertThatThrownBy(() -> LoanCashierMovementService.select(List.of(own, second), null))
                .isInstanceOf(GeneralPlatformDomainRuleException.class);
        assertThat(LoanCashierMovementService.select(List.of(own, second), second.id())).isEqualTo(second);
    }
    @Test void usesConfiguredInstrumentAndDoesNotTreatAllNonCashAsCheques() {
        assertThat(LoanCashierMovementService.instrument(true, "CASH", "Cash")).isEqualTo("CASH");
        assertThat(LoanCashierMovementService.instrument(false, "CHEQUE", "Renamed payment")).isEqualTo("CHEQUE");
        assertThat(LoanCashierMovementService.instrument(false, null, "Cheque")).isEqualTo("CHEQUE");
        assertThat(LoanCashierMovementService.instrument(false, "CREDESAL_CHEQUE_AJENO", "Cheque ajeno")).isEqualTo("CHEQUE");
        assertThat(LoanCashierMovementService.instrument(false, null, "Cheque ajeno")).isEqualTo("CHEQUE");
        assertThat(LoanCashierMovementService.instrument(false, "BANK_TRANSFER", "Cheque")).isNull();
        assertThat(LoanCashierMovementService.instrument(false, null, "Bank transfer")).isNull();
    }
    @Test void insufficientNetCashDoesNotRecordMovement() {
        var transaction = mock(LoanTransaction.class);
        var selection = new LoanCashierMovementService.Selection(own, "CASH", 8L, 7L, new BigDecimal("20.00"));
        assertThatThrownBy(() -> service.capture(selection, transaction, new BigDecimal("20.01")))
                .isInstanceOf(GeneralPlatformDomainRuleException.class);
        verifyNoInteractions(jdbc);
        verify(transaction, never()).setCashierId(any());
    }
    @Test void noSessionDecisionIsRecordedWithoutInventingCashierMovement() {
        var transaction = mock(LoanTransaction.class);
        service.capture(new LoanCashierMovementService.Selection(null, "CASH", 8L, 7L, null), transaction, BigDecimal.TEN);
        verify(transaction).setCashierRoutingEvaluated(true);
        verify(transaction, never()).setCashierId(any());
        verifyNoInteractions(jdbc);
    }
    @Test void delegatedMovementStoresBothIdentitiesAndNetAmount() {
        var transaction = mock(LoanTransaction.class);
        when(transaction.getId()).thenReturn(21L);
        try (var dates = mockStatic(DateUtils.class)) {
            var date = LocalDate.of(2026, 12, 4);
            dates.when(DateUtils::getBusinessLocalDate).thenReturn(date);
            service.capture(new LoanCashierMovementService.Selection(other, "CASH", 8L, null, new BigDecimal("100")),
                    transaction, new BigDecimal("95.25"));
            verify(transaction).setCashierId(5L);
            verify(jdbc).update(anyString(), eq(21L), eq(5L), eq(9L), eq(8L), isNull(), eq(true), eq("CASH"), eq(new BigDecimal("95.25")), eq(date));
        }
    }
    @Test void chequeCustodyDoesNotRequireOrConsumeAvailablePhysicalCash() {
        assertThat(CashierCashAuditServiceImpl.classifyCustody("REPAYMENT", "CHEQUE", false)).isEqualTo("NON_CASH");
        assertThat(CashierCashAuditServiceImpl.classifyCustody("DISBURSEMENT", "CASH", false)).isEqualTo("CASH_OUT");
        assertThat(CashierCashAuditServiceImpl.classifyCustody("REPAYMENT", "CASH", false)).isEqualTo("CASH_IN");
        assertThat(CashierCashAuditServiceImpl.classifyCustody("REPAYMENT", "CASH", true)).isEqualTo("REVERSED");
    }
    @Test void replayCopiesCustodyInsteadOfCreatingAnotherReceipt() {
        var original = mock(LoanTransaction.class);
        var replacement = mock(LoanTransaction.class);
        when(original.isCashierRoutingEvaluated()).thenReturn(true);
        when(original.getId()).thenReturn(21L);
        when(original.getCashierId()).thenReturn(5L);
        when(replacement.getId()).thenReturn(22L);
        service.replay(original, replacement);
        verify(replacement).setCashierId(5L);
        verify(replacement).setCashierRoutingEvaluated(true);
        verify(jdbc).update(contains("FROM m_loan_cashier_movement WHERE transaction_id=?"), eq(22L), eq(21L));
    }
    @Test void historicalReplayDoesNotInventCustodyAndReversedReplacementIsIgnored() {
        var original = mock(LoanTransaction.class);
        var replacement = mock(LoanTransaction.class);
        service.replay(original, replacement);
        when(original.isCashierRoutingEvaluated()).thenReturn(true);
        when(replacement.isReversed()).thenReturn(true);
        service.replay(original, replacement);
        verifyNoInteractions(jdbc);
    }
    @Test void openingCashIsSpendableAndUsesTheSelectedCurrency() {
        var summary = mock(org.apache.fineract.organisation.teller.data.CashierTransactionsWithSummaryData.class);
        when(summary.getNetCash()).thenReturn(new BigDecimal("5.25"));
        when(teller.retrieveCashierTransactionsWithSummary(eq(4L), eq(false), isNull(), isNull(), eq("USD"), any())).thenReturn(summary);
        when(jdbc.queryForObject(anyString(), eq(BigDecimal.class), eq(4L), eq("USD"))).thenReturn(new BigDecimal("100"));
        assertThat(service.availableCash(4L, "USD")).isEqualByComparingTo("105.25");
        verify(jdbc).queryForObject(contains("txn_type=105"), eq(BigDecimal.class), eq(4L), eq("USD"));
    }
}
