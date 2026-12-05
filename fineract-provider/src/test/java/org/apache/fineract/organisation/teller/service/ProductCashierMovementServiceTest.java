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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.portfolio.account.service.AccountAssociationsReadPlatformService;
import org.apache.fineract.portfolio.paymentdetail.domain.PaymentDetail;
import org.apache.fineract.portfolio.paymentdetail.service.CashierRoutingContext;
import org.apache.fineract.portfolio.paymentdetail.service.PaymentDefaultsContext;
import org.apache.fineract.portfolio.paymenttype.domain.PaymentType;
import org.apache.fineract.portfolio.savings.SavingsAccountTransactionType;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountTransaction;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class ProductCashierMovementServiceTest {

    EntityManager em = mock(EntityManager.class);
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    PlatformSecurityContext security = mock(PlatformSecurityContext.class);
    LoanCashierMovementService sessions = mock(LoanCashierMovementService.class);
    ProductCashierMovementService service = new ProductCashierMovementService(em, jdbc, security, sessions,
            mock(AccountAssociationsReadPlatformService.class));
    SavingsAccountTransaction tx = mock(SavingsAccountTransaction.class);
    SavingsAccount account = mock(SavingsAccount.class);
    PaymentDetail detail = mock(PaymentDetail.class);
    PaymentType method = mock(PaymentType.class);
    Office office = mock(Office.class);
    AtomicBoolean evaluated = new AtomicBoolean();
    Map<String, Object> bridge;

 @BeforeEach void setup() {
  when(em.find(SavingsAccountTransaction.class,1L)).thenReturn(tx);
  when(tx.getCashierOriginalTransactionId()).thenReturn(null);
  when(tx.getFundingBankAccountId()).thenReturn(null);when(tx.getFundingSourceGlAccountId()).thenReturn(null);when(account.getReinvestmentSourceAccountId()).thenReturn(null);
  when(tx.getId()).thenReturn(1L);when(tx.getSavingsAccount()).thenReturn(account);
  when(account.getId()).thenReturn(42L);when(account.office()).thenReturn(office);
  when(office.getId()).thenReturn(2L);when(office.getHierarchy()).thenReturn(".1.2.");
  AppUser actor=mock(AppUser.class);when(security.authenticatedUser()).thenReturn(actor);when(actor.getOffice()).thenReturn(office);
  MonetaryCurrency currency=mock(MonetaryCurrency.class);when(currency.getCode()).thenReturn("USD");when(account.getCurrency()).thenReturn(currency);
  when(tx.isCashierRoutingEvaluated()).thenAnswer(x->evaluated.get());doAnswer(x->{evaluated.set(x.getArgument(0));return null;}).when(tx).setCashierRoutingEvaluated(anyBoolean());
  when(tx.getTransactionType()).thenReturn(SavingsAccountTransactionType.DEPOSIT);when(tx.isDeposit()).thenReturn(true);
  when(tx.getPaymentDetail()).thenReturn(detail);when(detail.getPaymentType()).thenReturn(method);when(method.getIsCashPayment()).thenReturn(true);
  when(tx.getAmount()).thenReturn(BigDecimal.TEN);when(tx.getTransactionDate()).thenReturn(LocalDate.of(2026,12,4));
  var owner=new LoanCashierMovementService.Session(9L,20L,"Owner",3L,"Till",70L,false);
  when(sessions.prepareProduct(anyLong(),anyString(),any(),nullable(Long.class),any(),anyBoolean())).thenReturn(new LoanCashierMovementService.Selection(owner,"CASH",80L,30L,null));
  when(sessions.availableCash(anyLong(),anyString())).thenReturn(BigDecimal.valueOf(100));
  bridge=new HashMap<>(Map.of("newSavingsTransactions",List.of(Map.of("id",1L)),"isAccountTransfer",false,"currencyCode","USD"));
 }

    @Test
    void delegatedReceiptStoresBothIdentitiesAndIsNotCapturedTwice() {
        service.savings(bridge);
        service.savings(bridge);
        assertTrue(evaluated.get());
        verify(tx).setCashierId(9L);
        verify(jdbc).update(contains("INSERT INTO m_savings_cashier_movement"), eq(1L), eq(9L), eq(20L), eq(80L), eq(30L), eq(true),
                eq("CASH"), eq("IN"), eq(BigDecimal.TEN), eq(LocalDate.of(2026, 12, 4)));
        verify(sessions, times(1)).prepareProduct(anyLong(), anyString(), any(), nullable(Long.class), any(), anyBoolean());
    }

 @Test void noSessionDecisionRemainsUnlinkedWhenSessionsOpenLater() {
  when(sessions.prepareProduct(anyLong(),anyString(),any(),nullable(Long.class),any(),anyBoolean())).thenReturn(new LoanCashierMovementService.Selection(null,"CASH",80L,30L,null));
  service.savings(bridge);service.savings(bridge);
  assertTrue(evaluated.get());verify(jdbc,never()).update(anyString(),any(Object[].class));
  verify(sessions,times(1)).prepareProduct(anyLong(),anyString(),any(),nullable(Long.class),any(),anyBoolean());
 }

    @Test
    void internalTransferCannotBecomeCashEvenWithCashConfiguredMethod() {
        bridge.put("isAccountTransfer", true);
        service.savings(bridge);
        assertTrue(evaluated.get());
        verifyNoInteractions(sessions);
    }

    @Test
    void sourceExactImportDoesNotInventOrEvaluateCustody() {
        PaymentDefaultsContext.withoutDefaults(() -> {
            service.savings(bridge);
            return null;
        });
        assertFalse(evaluated.get());
        verifyNoInteractions(em, sessions, jdbc);
    }

 @Test void withdrawalCannotLeaveNegativePhysicalCash() {
  when(tx.isDeposit()).thenReturn(false);when(tx.isWithdrawal()).thenReturn(true);when(tx.getTransactionType()).thenReturn(SavingsAccountTransactionType.WITHDRAWAL);
  when(sessions.availableCash(9L,"USD")).thenReturn(BigDecimal.ONE.negate());
  assertThrows(GeneralPlatformDomainRuleException.class,()->service.savings(bridge));
 }

 @Test void noncashAncillaryInterestDoesNotReuseThePrimaryCashSelection() {
  when(tx.isDeposit()).thenReturn(false);when(tx.getTransactionType()).thenReturn(SavingsAccountTransactionType.INTEREST_POSTING);when(method.getIsCashPayment()).thenReturn(false);
  service.savings(bridge);verifyNoInteractions(sessions);assertTrue(evaluated.get());
 }

 @Test void adjustmentCopiesOriginalCustodyInsteadOfChoosingNewSession() {
  when(tx.getCashierOriginalTransactionId()).thenReturn(2L);
  var original=mock(SavingsAccountTransaction.class);when(original.getFundingBankAccountId()).thenReturn(null);when(original.getFundingSourceGlAccountId()).thenReturn(null);when(original.getSavingsAccount()).thenReturn(account);when(em.find(SavingsAccountTransaction.class,2L)).thenReturn(original);
  when(jdbc.queryForList(contains("m_savings_cashier_movement"),eq(2L))).thenReturn(List.of(Map.of("cashier_id",9L,"instrument","CASH","direction","IN")));
  service.savings(bridge);verify(sessions).lockProductSession(2L,9L);verify(sessions,never()).prepareProduct(anyLong(),anyString(),any(),nullable(Long.class),any(),anyBoolean());
  verify(tx).setCashierId(9L);verify(jdbc).update(contains("SELECT ?,cashier_id,session_staff_id,confirmed_by_user_id"),eq(1L),eq(BigDecimal.TEN),eq(2L));
 }

 @Test void closedOriginalSessionRejectsCorrection() {
  when(tx.isReversed()).thenReturn(true);
  when(jdbc.queryForList(contains("m_savings_cashier_movement"),eq(1L))).thenReturn(List.of(Map.of("cashier_id",9L,"instrument","CASH","direction","IN")));
  when(sessions.lockProductSession(2L,9L)).thenThrow(new GeneralPlatformDomainRuleException("closed","closed"));
  assertThrows(GeneralPlatformDomainRuleException.class,()->service.savings(bridge));
 }

    @Test
    void commandSelectionIsRestoredAfterFailureAndNestedExecution() {
        JsonCommand selected = mock(JsonCommand.class);
        when(selected.parameterExists("cashierId")).thenReturn(true);
        when(selected.longValueOfParameterNamed("cashierId")).thenReturn(9L);
        JsonCommand blank = mock(JsonCommand.class);
        assertThrows(IllegalStateException.class, () -> CashierRoutingContext.execute(selected, () -> {
            assertEquals(9L, CashierRoutingContext.requested());
            CashierRoutingContext.execute(blank, () -> {
                assertNull(CashierRoutingContext.requested());
                return null;
            });
            assertEquals(9L, CashierRoutingContext.requested());
            throw new IllegalStateException();
        }));
        assertNull(CashierRoutingContext.requested());
    }

 @Test void ambiguousLegacyCustodyCannotSilentlyMoveToTheCorrectingUser() {
  when(tx.isReversed()).thenReturn(true);
  when(jdbc.queryForObject(contains("legacy_session"),eq(Integer.class),eq(1L))).thenReturn(1);
  assertThrows(GeneralPlatformDomainRuleException.class,()->service.savings(bridge));
  verifyNoInteractions(sessions);
 }

    @Test
    void accountingFeeCannotCollectAgainEvenWithCashDetails() {
        var client = mock(org.apache.fineract.portfolio.client.domain.Client.class);
        var fee = mock(org.apache.fineract.portfolio.client.domain.ClientTransaction.class);
        when(em.find(org.apache.fineract.portfolio.client.domain.ClientTransaction.class, 77L)).thenReturn(fee);
        when(fee.getClient()).thenReturn(client);
        when(client.getOffice()).thenReturn(office);
        service.client(77L);
        verify(fee).setCashierRoutingEvaluated(true);
        verify(fee).setCashierId(null);
        verifyNoInteractions(jdbc, sessions);
    }

    @Test
    void mappedBankWinsOverCashMethodFlag() {
        var accounting = mock(org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper.class);
        var treasury = mock(org.apache.fineract.portfolio.treasury.service.TreasuryProductLinkService.class);
        var product = mock(org.apache.fineract.portfolio.savings.domain.SavingsProduct.class);
        var bank = mock(org.apache.fineract.portfolio.treasury.domain.TreasuryBankAccount.class);
        var gl = mock(org.apache.fineract.accounting.glaccount.domain.GLAccount.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "accounting", accounting);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "treasury", treasury);
        when(account.savingsProduct()).thenReturn(product);
        when(product.isCashBasedAccountingEnabled()).thenReturn(true);
        when(account.productId()).thenReturn(4L);
        when(method.getId()).thenReturn(5L);
        when(accounting.getLinkedGLAccountForSavingsProduct(eq(4L), anyInt(), eq(5L))).thenReturn(gl);
        when(gl.getId()).thenReturn(6L);
        when(bank.getId()).thenReturn(7L);
        when(treasury.resolveSavingsBank(4L, 5L)).thenReturn(bank);
        var bankId = new java.util.concurrent.atomic.AtomicReference<Long>();
        doAnswer(x -> {
            bankId.set(x.getArgument(0));
            return null;
        }).when(tx).setFundingBankAccountId(nullable(Long.class));
        when(tx.getFundingBankAccountId()).thenAnswer(x -> bankId.get());
        service.savings(bridge);
        verify(tx).setFundingSourceGlAccountId(6L);
        assertEquals(7L, bankId.get());
        verifyNoInteractions(sessions);
    }

 @Test void bankCorrectionRetainsResolvedSourceWithoutNewSelection() {
  when(tx.getCashierOriginalTransactionId()).thenReturn(2L);
  var original=mock(SavingsAccountTransaction.class);when(original.getSavingsAccount()).thenReturn(account);
  when(original.getFundingBankAccountId()).thenReturn(7L);when(original.getFundingSourceGlAccountId()).thenReturn(6L);
  when(em.find(SavingsAccountTransaction.class,2L)).thenReturn(original);
  service.savings(bridge);
  verify(tx).setFundingBankAccountId(7L);verify(tx).setFundingSourceGlAccountId(6L);verifyNoInteractions(sessions);
 }

    @Test
    void internalSettlementScopeRestoresAfterFailure() {
        assertThrows(IllegalStateException.class, () -> CashierRoutingContext.internalSettlement(() -> {
            service.savings(bridge);
            assertTrue(CashierRoutingContext.isInternalSettlement());
            throw new IllegalStateException();
        }));
        assertFalse(CashierRoutingContext.isInternalSettlement());
        verify(tx).setInternalSettlement(true);
        verifyNoInteractions(sessions);
    }

}
