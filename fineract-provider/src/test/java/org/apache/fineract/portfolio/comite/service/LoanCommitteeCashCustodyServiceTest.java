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

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.teller.data.CashierTransactionDataValidator;
import org.apache.fineract.organisation.teller.domain.Cashier;
import org.apache.fineract.organisation.teller.domain.CashierRepository;
import org.apache.fineract.organisation.teller.domain.CashierTransaction;
import org.apache.fineract.organisation.teller.domain.CashierTransactionRepository;
import org.apache.fineract.portfolio.comite.domain.LoanCommitteeFundingOperation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

class LoanCommitteeCashCustodyServiceTest {

    final LocalDate date = LocalDate.of(2026, 12, 3);
    final PlatformSecurityContext security = mock(PlatformSecurityContext.class, Answers.RETURNS_DEEP_STUBS);
    final CashierTransactionDataValidator validator = mock(CashierTransactionDataValidator.class);
    final CashierRepository cashiers = mock(CashierRepository.class);
    final CashierTransactionRepository transactions = mock(CashierTransactionRepository.class);
    final Cashier cashier = mock(Cashier.class, Answers.RETURNS_DEEP_STUBS);
    final LoanCommitteeCashCustodyService service = new LoanCommitteeCashCustodyService(security, validator, cashiers, mock(org.apache.fineract.organisation.teller.service.LoanCashierMovementService.class), transactions);
    LoanCommitteeFundingOperation op;
    final Map<Long, CashierTransaction> saved = new HashMap<>();

    @BeforeEach
    void setup() {
        ThreadLocalContextUtil.setBusinessDates(new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, date)));
        ThreadLocalContextUtil.setTenant(
                FineractPlatformTenant.builder().id(1L).tenantIdentifier("test").name("test").timezoneId("America/El_Salvador").build());
        when(security.authenticatedUser().getStaff().getId()).thenReturn(7L);
        when(cashiers.findByStaffIdForRefinancingUpdate(7L)).thenReturn(List.of(cashier));
        when(cashiers.findById(6L)).thenReturn(Optional.of(cashier));
        when(cashier.getId()).thenReturn(6L);
        when(cashier.getTeller().getOffice().getId()).thenReturn(1L);
        when(cashier.getTeller().getStatus()).thenReturn(300);
        when(cashier.getStartDate()).thenReturn(date.minusDays(1));
        when(cashier.getIsFullDay()).thenReturn(true);
        when(cashier.getClosingBalance()).thenReturn(null);
        when(cashier.getEndDate()).thenReturn(null);
        when(cashier.getTeller().getStartDate()).thenReturn(null);
        when(cashier.getTeller().getEndDate()).thenReturn(null);
        when(transactions.saveAndFlush(any())).thenAnswer(a -> {
            CashierTransaction t = a.getArgument(0);
            t.setId((long) saved.size() + 1);
            saved.put(t.getId(), t);
            return t;
        });
        when(transactions.findById(anyLong())).thenAnswer(a -> Optional.ofNullable(saved.get(a.getArgument(0))));
        op = operation(5L, 542L, "480.22");
    }

    @AfterEach
    void cleanup() {
        ThreadLocalContextUtil.reset();
    }

    @Test
    void receiptAndReturnAreExactLoanSharesWithSessionOwnership() {
        LoanCommitteeFundingOperation b = operation(6L, 543L, "672.32");
        service.receive(op, date);
        service.receive(b, date);
        assertEquals(new BigDecimal("1152.54"),
                saved.values().stream().map(CashierTransaction::getTxnAmount).reduce(BigDecimal.ZERO, BigDecimal::add));
        assertEquals(6L, op.getCashierId());
        assertTrue(service.hasReceipt(op));
        assertTrue(service.hasReceipt(b));
        service.returnFunds(op);
        assertNotNull(op.getCashierReturnId());
        assertFalse(service.hasReceipt(op));
        assertTrue(service.hasReceipt(b));
        CashierTransaction returned = saved.get(op.getCashierReturnId());
        assertEquals(102, returned.getTxnType());
        assertEquals(new BigDecimal("480.22"), returned.getTxnAmount());
        assertEquals(5L, returned.getEntityId());
        assertEquals("COMITE_FUNDING", returned.getEntityType());
        assertThrows(RuntimeException.class, () -> service.returnFunds(op));
        assertEquals(3, saved.size());
    }

    @Test
    void receiptCannotBeRepeatedOrBackdated() {
        assertThrows(RuntimeException.class, () -> service.receive(op, date.minusDays(1)));
        service.receive(op, date);
        assertThrows(RuntimeException.class, () -> service.receive(op, date));
        assertEquals(1, saved.size());
    }

    @Test void missingAmbiguousClosedAndWrongOfficeCashiersCannotReceiveCash() {
        when(cashiers.findByStaffIdForRefinancingUpdate(7L)).thenReturn(List.of());
        assertThrows(RuntimeException.class, () -> service.receive(op, date));
        when(cashiers.findByStaffIdForRefinancingUpdate(7L)).thenReturn(List.of(cashier, cashier));
        assertThrows(RuntimeException.class, () -> service.receive(op, date));
        when(cashiers.findByStaffIdForRefinancingUpdate(7L)).thenReturn(List.of(cashier));
        when(cashier.getClosingBalance()).thenReturn(BigDecimal.ZERO);
        assertThrows(RuntimeException.class, () -> service.receive(op, date));
        when(cashier.getClosingBalance()).thenReturn(null);
        when(cashier.getTeller().getOffice().getId()).thenReturn(2L);
        assertThrows(RuntimeException.class, () -> service.receive(op, date));
        verifyNoInteractions(transactions);
    }

    @Test
    void changedReceiptAndDifferentCashierBlockPayoutOrReturn() {
        assertFalse(service.hasReceipt(op));
        assertThrows(RuntimeException.class, () -> service.requireAvailable(op));
        service.receive(op, date);
        saved.get(op.getCashierReceiptId()).setTxnAmount(new BigDecimal("500"));
        assertFalse(service.hasReceipt(op));
        assertThrows(RuntimeException.class, () -> service.returnFunds(op));
        saved.get(op.getCashierReceiptId()).setTxnAmount(op.getAmount());
        when(cashier.getId()).thenReturn(9L);
        assertThrows(RuntimeException.class, () -> service.requireAvailable(op));
        assertEquals(1, saved.size());
    }

    @Test
    void insufficientCashPreventsOperationalReturn() {
        service.receive(op, date);
        doThrow(new IllegalStateException("Insufficient physical cash")).when(validator).validateSettleCashAndCashOutTransactions(6L, "USD",
                op.getAmount());
        assertThrows(RuntimeException.class, () -> service.returnFunds(op));
        assertNull(op.getCashierReturnId());
        assertEquals(1, saved.size());
    }

    private LoanCommitteeFundingOperation operation(long id, long loan, String amount) {
        var o = new LoanCommitteeFundingOperation();
        o.setId(id);
        o.setLoanId(loan);
        o.setOfficeId(1L);
        o.setSessionId(18L);
        o.setCurrencyCode("USD");
        o.setAmount(new BigDecimal(amount));
        return o;
    }
}
