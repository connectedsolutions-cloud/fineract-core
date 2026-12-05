package org.apache.fineract.organisation.teller.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.portfolio.loanaccount.data.*;
import org.apache.fineract.portfolio.loanaccount.domain.*;
import org.apache.fineract.portfolio.paymentdetail.domain.PaymentDetail;
import org.apache.fineract.portfolio.paymentdetail.service.PaymentDefaultsContext;
import org.apache.fineract.portfolio.treasury.service.TreasuryProductLinkService;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

class LoanSettlementMovementServiceTest {

    EntityManager em = mock(EntityManager.class);
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    LoanCashierMovementService sessions = mock(LoanCashierMovementService.class);
    LoanSettlementMovementService service = new LoanSettlementMovementService(em, jdbc, sessions);
    AccountingBridgeDataDTO bridge = mock(AccountingBridgeDataDTO.class);
    LoanTransaction tx = mock(LoanTransaction.class);
    Loan loan = mock(Loan.class);
    PaymentDetail detail = mock(PaymentDetail.class);
    AtomicBoolean evaluated = new AtomicBoolean();

    @BeforeEach
    void setup() {
        var paymentType = mock(org.apache.fineract.portfolio.paymenttype.domain.PaymentType.class);
        when(detail.getPaymentType()).thenReturn(paymentType);
        when(paymentType.getId()).thenReturn(1L);
        var item = mock(AccountingBridgeLoanTransactionDTO.class);
        when(item.getId()).thenReturn(1L);
        when(bridge.getNewLoanTransactions()).thenReturn(List.of(item));
        when(em.find(LoanTransaction.class, 1L)).thenReturn(tx);
        when(tx.getId()).thenReturn(1L);
        when(tx.getLoan()).thenReturn(loan);
        when(tx.getTypeOf()).thenReturn(LoanTransactionType.CREDIT_BALANCE_REFUND);
        when(tx.getAmount()).thenReturn(BigDecimal.TEN);
        when(tx.getTransactionDate()).thenReturn(LocalDate.of(2026, 12, 4));
        when(tx.getPaymentDetail()).thenReturn(detail);
        when(tx.isCashierRoutingEvaluated()).thenAnswer(x -> evaluated.get());
        doAnswer(x -> {
            evaluated.set(x.getArgument(0));
            return null;
        }).when(tx).setCashierRoutingEvaluated(anyBoolean());
        when(loan.getOfficeId()).thenReturn(2L);
        when(loan.getCurrencyCode()).thenReturn("USD");
    }

    @Test
    void marksDecisionBeforeCheckingFundsAndDoesNotCaptureTwice() {
        doAnswer(x -> {
            assertTrue(evaluated.get());
            return null;
        }).when(sessions).prepare(eq(loan), eq(detail), nullable(Long.class), any(), eq(true));
        service.route(bridge);
        service.route(bridge);
        verify(sessions, times(1)).prepare(eq(loan), eq(detail), nullable(Long.class), any(), eq(true));
        verify(sessions).capture(null, tx, BigDecimal.TEN);
    }

 @Test void internalLoanRefundCannotBecomeAnotherPhysicalHandover(){when(bridge.isAccountTransfer()).thenReturn(true);service.route(bridge);assertTrue(evaluated.get());verify(tx).setInternalSettlement(true);verifyNoInteractions(sessions);}

    @Test
    void bankMappingOverridesCashFlagAndFreezesOriginalSource() {
        var accounting = mock(AccountingProcessorHelper.class);
        var treasury = mock(TreasuryProductLinkService.class);
        ReflectionTestUtils.setField(service, "accounting", accounting);
        ReflectionTestUtils.setField(service, "treasury", treasury);
        var method = mock(org.apache.fineract.portfolio.paymenttype.domain.PaymentType.class);
        when(detail.getPaymentType()).thenReturn(method);
        when(method.getId()).thenReturn(5L);
        when(method.getIsCashPayment()).thenReturn(true);
        var gl = mock(org.apache.fineract.accounting.glaccount.domain.GLAccount.class);
        var bank = mock(org.apache.fineract.portfolio.treasury.domain.TreasuryBankAccount.class);
        when(bridge.isCashBasedAccountingEnabled()).thenReturn(true);
        when(bridge.getLoanProductId()).thenReturn(4L);
        when(accounting.getLinkedGLAccountForLoanProduct(eq(4L), anyInt(), eq(5L))).thenReturn(gl);
        when(gl.getId()).thenReturn(6L);
        when(treasury.resolveLoanBank(4L, 5L)).thenReturn(bank);
        when(bank.getId()).thenReturn(7L);
        service.route(bridge);
        verify(tx).setFundingSourceGlAccountId(6L);
        verify(tx).setFundingBankAccountId(7L);
        verifyNoInteractions(sessions);
    }

 @Test void closedOriginalRefundSessionRejectsUndo(){when(tx.isReversed()).thenReturn(true);when(jdbc.queryForList(contains("m_loan_cashier_movement"),eq(1L))).thenReturn(List.of(Map.of("cashier_id",9L,"instrument","CASH")));when(sessions.lockProductSession(2L,9L)).thenThrow(new GeneralPlatformDomainRuleException("closed","closed"));assertThrows(GeneralPlatformDomainRuleException.class,()->service.route(bridge));}

    @Test
    void sourceExactHistoryDoesNotInventRefundCustody() {
        PaymentDefaultsContext.withoutDefaults(() -> {
            service.route(bridge);
            return null;
        });
        verifyNoInteractions(em, jdbc, sessions);
    }

 @Test void historicalRefundCannotAcquireCustodyByStaffInference(){when(tx.isReversed()).thenReturn(true);when(jdbc.queryForObject(contains("m_cashiers"),eq(Integer.class),eq(1L))).thenReturn(1);assertThrows(GeneralPlatformDomainRuleException.class,()->service.route(bridge));}

 @Test void returnedMerchantFundsAreReceiptsRatherThanCustomerPayouts(){when(tx.getTypeOf()).thenReturn(LoanTransactionType.MERCHANT_ISSUED_REFUND);service.route(bridge);verify(sessions).prepare(eq(loan),eq(detail),nullable(Long.class),any(),eq(false));}

    @Test
    void refundProjectionKeepsDirectionsAndChequeSeparation() {
        for (String type : List.of("REFUND", "REFUND_FOR_ACTIVE_LOAN", "CREDIT_BALANCE_REFUND")) {
            assertEquals("CASH_OUT", CashierCashAuditServiceImpl.classifyCustody(type, "CASH", false));
            assertEquals("NON_CASH", CashierCashAuditServiceImpl.classifyCustody(type, "CHEQUE", false));
        }
        assertEquals("CASH_IN", CashierCashAuditServiceImpl.classifyCustody("MERCHANT_ISSUED_REFUND", "CASH", false));
    }

    @Test
    void recoveryReceiptUsesTheSameSourceBoundaryAsReturnedFunds() {
        when(tx.getTypeOf()).thenReturn(LoanTransactionType.RECOVERY_REPAYMENT);
        service.route(bridge);
        verify(sessions).prepare(eq(loan), eq(detail), nullable(Long.class), any(), eq(false));
        verify(sessions).capture(null, tx, BigDecimal.TEN);
    }

    @Test
    void unknownAuditTypeRemainsUnverifiedInsteadOfFailingTheSessionAudit() {
        assertEquals("UNVERIFIED", CashierCashAuditServiceImpl.classifyCustody(null, "CASH", false));
    }

    @Test
    void projectionCatalogUsesCanonicalNativeTransactionIds() throws Exception {
        try (var resource = getClass().getResourceAsStream("/db/changelog/tenant/parts/0462_loan_refund_projection_catalog.xml")) {
            assertNotNull(resource);
            String catalog = new String(resource.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            for (var type : List.of(LoanTransactionType.CREDIT_BALANCE_REFUND, LoanTransactionType.MERCHANT_ISSUED_REFUND,
                    LoanTransactionType.PAYOUT_REFUND)) {
                assertTrue(catalog.contains("type_enum'," + type.getValue() + ",'" + type.getCode() + "','" + type.name() + "'"),
                        type.name());
            }
        }
    }
}
