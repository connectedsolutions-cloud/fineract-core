package org.apache.fineract.organisation.teller.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.organisation.monetary.data.CurrencyData;
import org.apache.fineract.organisation.monetary.domain.ApplicationCurrency;
import org.apache.fineract.organisation.monetary.domain.ApplicationCurrencyRepositoryWrapper;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepositoryWrapper;
import org.apache.fineract.portfolio.loanaccount.service.LoanReadPlatformServiceImpl;
import org.apache.fineract.portfolio.paymenttype.service.PaymentTypeReadPlatformService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class LoanRecoveryTemplateTest {

    @Test
    void recoveryFormReceivesItsAmountCurrencyAndBusinessDate() {
        var service = mock(LoanReadPlatformServiceImpl.class, CALLS_REAL_METHODS);
        var loans = mock(LoanRepositoryWrapper.class);
        var currencies = mock(ApplicationCurrencyRepositoryWrapper.class);
        var methods = mock(PaymentTypeReadPlatformService.class);
        var loan = mock(Loan.class);
        var currency = mock(ApplicationCurrency.class);
        var data = mock(CurrencyData.class);
        ReflectionTestUtils.setField(service, "loanRepositoryWrapper", loans);
        ReflectionTestUtils.setField(service, "applicationCurrencyRepository", currencies);
        ReflectionTestUtils.setField(service, "paymentTypeReadPlatformService", methods);
        when(loans.findOneWithNotFoundDetection(42L, true)).thenReturn(loan);
        when(loan.getTotalWrittenOff()).thenReturn(BigDecimal.TEN);
        when(currencies.findOneWithNotFoundDetection(loan.getCurrency())).thenReturn(currency);
        when(currency.toData()).thenReturn(data);
        when(methods.retrieveAllPaymentTypes()).thenReturn(List.of());
        var date = LocalDate.of(2026, 12, 4);
        try (var dates = mockStatic(DateUtils.class)) {
            dates.when(DateUtils::getBusinessLocalDate).thenReturn(date);
            var result = service.retrieveRecoveryPaymentTemplate(42L);
            assertSame(data, result.getCurrency());
            assertEquals(date, result.getDate());
            assertEquals(BigDecimal.TEN, result.getAmount());
        }
    }
}
