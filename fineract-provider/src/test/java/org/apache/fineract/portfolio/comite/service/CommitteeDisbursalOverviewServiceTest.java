package org.apache.fineract.portfolio.comite.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.portfolio.comite.domain.*;
import org.apache.fineract.portfolio.loanaccount.domain.*;
import org.apache.fineract.portfolio.loanaccount.service.LoanChargeService;
import org.junit.jupiter.api.*;

class CommitteeDisbursalOverviewServiceTest {

    final LoanRepository loans = mock(LoanRepository.class);
    final LoanCommitteeFundingRepository funding = mock(LoanCommitteeFundingRepository.class);
    final LoanChargeService charges = mock(LoanChargeService.class);
    final CommitteeDisbursalOverviewService service = new CommitteeDisbursalOverviewService(loans, funding, charges);

    @BeforeEach
    void setup() {
        ThreadLocalContextUtil.setBusinessDates(new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, LocalDate.of(2026, 12, 3))));
    }

    @AfterEach
    void cleanup() {
        ThreadLocalContextUtil.reset();
    }

    Loan loan(long id,String currency,Boolean cash,String amount) {
        Loan l=mock(Loan.class,RETURNS_DEEP_STUBS);
        when(l.getId()).thenReturn(id);when(l.getOfficeId()).thenReturn(1L);when(l.getCurrencyCode()).thenReturn(currency);
        when(loans.findById(id)).thenReturn(Optional.of(l));
        if(cash==null) when(l.getDisbursalMethodPaymentType()).thenReturn(null);
        else when(l.getDisbursalMethodPaymentType().getIsCashPayment()).thenReturn(cash);
        var op=new LoanCommitteeFundingOperation();op.setSessionId(19L);op.setAmount(new BigDecimal(amount));
        when(funding.findFirstByLoanIdOrderByIdDesc(id)).thenReturn(Optional.of(op));return l;
    }

    @Test
    void groupsUniqueSelectedLoansByConfiguredMethodAndCurrencyUsingFrozenAmounts() {
        loan(544, "USD", true, "480.22");
        loan(545, "USD", true, "672.32");
        loan(546, "USD", false, "90");
        loan(547, "EUR", false, "80");
        var rows = service.summary(19L, 1L, List.of(544L, 544L, 545L, 546L, 547L));
        assertEquals(2, rows.size());
        var usd = rows.stream().filter(x -> x.get("currencyCode").equals("USD")).findFirst().orElseThrow();
        assertEquals(3, usd.get("loanCount"));
        assertEquals(new BigDecimal("1152.54"), usd.get("cashAmount"));
        assertEquals(new BigDecimal("1242.54"), usd.get("totalNetAmount"));
        assertEquals(new BigDecimal("90"), usd.get("nonCashAmount"));
    }

    @Test
    void unknownMethodIsExplicitAndHistoricalMissingOwnershipDoesNotGuessPrincipal() {
        Loan l = loan(1, "USD", null, "100");
        when(funding.findFirstByLoanIdOrderByIdDesc(1L)).thenReturn(Optional.empty());
        when(l.isComitePreProcessed()).thenReturn(true);
        var row = service.summary(19L, 1L, List.of(1L)).getFirst();
        assertEquals(1, row.get("unknownMethodCount"));
        assertEquals(1, row.get("missingAmountCount"));
        assertNull(service.netAmount(l, 19L));
    }

    @Test
    void everyDisbursalMethodDeductsAvailableToDisburseCharges() {
        for (Boolean cash : new Boolean[] { true, false, null }) {
            Loan l = loan(2, "USD", cash, "100");
            when(funding.findFirstByLoanIdOrderByIdDesc(2L)).thenReturn(Optional.empty());
            when(l.getPrincipal().getAmount()).thenReturn(new BigDecimal("100"));
            when(charges.deriveSumTotalChargesDueAtDisbursementForNetDisbursal(eq(l), any())).thenReturn(BigDecimal.ZERO);
            when(charges.deriveAvailableToDisburseChargesForNetDisbursal(eq(l), any())).thenReturn(new BigDecimal("10"));
            assertEquals(new BigDecimal("90"), service.netAmount(l, 19L));
        }
    }
}
