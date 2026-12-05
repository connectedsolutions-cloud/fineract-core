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

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.organisation.monetary.domain.*;
import org.apache.fineract.portfolio.paymentdetail.domain.*;
import org.apache.fineract.portfolio.paymentdetail.service.*;
import org.apache.fineract.portfolio.paymenttype.domain.*;
import org.junit.jupiter.api.*;
import org.mockito.MockedStatic;

class PaymentDefaultsTest {

    PaymentType cash = new PaymentType("Cash", "", true, 1L, "CASH", true);
    PaymentType internal = new PaymentType("Internal", "", false, 2L, "INTERNAL", true);
    PaymentDefaultsProfile profile = new PaymentDefaultsProfile();
    SavingsProduct product = new SavingsProduct();
    SavingsAccount account = mock(SavingsAccount.class);
    LocalDate date = LocalDate.of(2026, 12, 4);
    Money amount = mock(Money.class);
    MockedStatic<DateUtils> dates;

    @BeforeEach void setup() {
        when(amount.getAmount()).thenReturn(BigDecimal.TEN);
        dates = mockStatic(DateUtils.class); dates.when(DateUtils::getBusinessLocalDate).thenReturn(date);
        product.initializePaymentDefaults(profile); when(account.savingsProduct()).thenReturn(product);
        for (String op: PaymentDefaultsService.OPERATIONS) profile.setMethod(op, internal);
        profile.setMethod("DEPOSIT", cash); profile.setMethod("WITHDRAWAL", cash);
    }

    @AfterEach
    void cleanup() {
        dates.close();
    }

    @Test
    void generatedInterestAndFeesResolveNoncashDetails() {
        var events = List.of(SavingsAccountTransaction.interestPosting(account, null, date, amount, false),
                SavingsAccountTransaction.annualFee(account, null, date, amount),
                SavingsAccountTransaction.withdrawalFee(account, null, date, amount, null),
                SavingsAccountTransaction.charge(account, null, date, amount),
                SavingsAccountTransaction.waiver(account, null, date, amount),
                SavingsAccountTransaction.overdraftInterest(account, null, date, amount, false));
        assertThat(events).allSatisfy(tx -> assertThat(tx.getPaymentDetail().getPaymentType()).isSameAs(internal));
    }

    @Test
    void productCanDeliberatelyConfigureCashInterestWithoutChangingPriorDetails() {
        var before = SavingsAccountTransaction.interestPosting(account, null, date, amount, false);
        product.setPaymentDefault("INTEREST_POSTING", cash);
        var after = SavingsAccountTransaction.interestPosting(account, null, date, amount, false);
        assertThat(before.getPaymentDetail().getPaymentType()).isSameAs(internal);
        assertThat(after.getPaymentDetail().getPaymentType()).isSameAs(cash);
    }

    @Test
    void tenantChangesAreInheritedAndAnOverrideCanBeRemoved() {
        product.setPaymentDefault("DEPOSIT", internal);
        assertThat(product.defaultPaymentDetail("DEPOSIT").getPaymentType()).isSameAs(internal);
        product.setPaymentDefault("DEPOSIT", null);
        assertThat(product.defaultPaymentDetail("DEPOSIT").getPaymentType()).isSameAs(cash);
        profile.setMethod("DEPOSIT", internal);
        assertThat(product.defaultPaymentDetail("DEPOSIT").getPaymentType()).isSameAs(internal);
    }

    @Test
    void explicitMethodAndCopiedTransactionKeepOriginalMethod() {
        var explicit = PaymentDetail.instance(internal, null, null, null, null, null);
        var tx = SavingsAccountTransaction.deposit(account, null, explicit, date, amount, null);
        assertThat(tx.getPaymentDetail()).isSameAs(explicit);
        profile.setMethod("DEPOSIT", cash);
        assertThat(SavingsAccountTransaction.copyTransaction(tx).getPaymentDetail()).isSameAs(explicit);
    }

    @Test
    void blankExternalDepositAndWithdrawalResolveProductDefaults() {
        assertThat(SavingsAccountTransaction.deposit(account, null, null, date, amount, null).getPaymentDetail().getPaymentType())
                .isSameAs(cash);
        assertThat(SavingsAccountTransaction.withdrawal(account, null, null, date, amount, null).getPaymentDetail().getPaymentType())
                .isSameAs(cash);
    }

    @Test
    void missingConfigurationFailsRatherThanCreatingAnotherBlank() {
        profile.setMethod("INTEREST_POSTING", null);
        assertThatThrownBy(() -> SavingsAccountTransaction.interestPosting(account, null, date, amount, false))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void detachedMaturitySimulationDoesNotRequireAPaymentOrProduct() {
        assertThat(SavingsAccountTransaction.deposit(null, null, null, date, amount, null).getPaymentDetail()).isNull();
    }

    @Test
    void commandFallbackPersistsDetailAndExplicitChoiceWins() {
        var profiles = mock(PaymentDefaultsProfileRepository.class);
        when(profiles.findById(1L)).thenReturn(Optional.of(profile));
        var details = mock(PaymentDetailRepository.class);
        when(details.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
        var types = mock(PaymentTypeRepositoryWrapper.class);
        var service = new PaymentDetailWritePlatformServiceJpaRepositoryImpl(details, new PaymentDefaultsService(profiles), types);
        var command = mock(JsonCommand.class);
        when(command.longValueOfParameterNamed("paymentTypeId")).thenReturn(null);
        var changes = new HashMap<String, Object>();
        assertThat(service.createAndPersistPaymentDetailOrDefault(command, changes, "CLIENT_WAIVER").getPaymentType()).isSameAs(internal);
        when(command.longValueOfParameterNamed("paymentTypeId")).thenReturn(8L);
        when(types.findOneWithNotFoundDetection(8L)).thenReturn(cash);
        assertThat(service.createAndPersistPaymentDetailOrDefault(command, changes, "CLIENT_WAIVER").getPaymentType()).isSameAs(cash);
        verify(details, times(2)).saveAndFlush(any());
    }

    @Test
    void sourceExactScopePreservesMissingInstrumentAndRestoresDefaultsAfterFailure() {
        assertThat(PaymentDefaultsContext.withoutDefaults(() -> SavingsAccountTransaction.deposit(account, null, null, date, amount, null))
                .getPaymentDetail()).isNull();
        assertThatThrownBy(() -> PaymentDefaultsContext.withoutDefaults(() -> {
            throw new IllegalArgumentException("test");
        })).isInstanceOf(IllegalArgumentException.class);
        assertThat(PaymentDefaultsContext.isSuppressed()).isFalse();
        assertThat(SavingsAccountTransaction.deposit(account, null, null, date, amount, null).getPaymentDetail()).isNotNull();
    }

    private JsonCommand validationCommand(String extra) {
        var command = mock(JsonCommand.class);
        String json = "{\"transactionDate\":\"2026-12-04\",\"transactionAmount\":10,\"locale\":\"en\",\"dateFormat\":\"yyyy-MM-dd\"" + extra
                + "}";
        when(command.json()).thenReturn(json);
        when(command.parsedJson()).thenReturn(com.google.gson.JsonParser.parseString(json));
        return command;
    }

    @Test
    void requiredMethodValidationAcceptsResolvedDefaultWithReceiptDetails() {
        var validator = new org.apache.fineract.portfolio.savings.data.SavingsAccountTransactionDataValidator(
                new org.apache.fineract.infrastructure.core.serialization.FromJsonHelper(),
                mock(org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService.class));
        validator.validate(validationCommand(",\"receiptNumber\":\"QA-receipt\""), 5L);
    }

    @Test
    void requiredMethodValidationStillRejectsUnresolvedAndInvalidMethods() {
        var validator = new org.apache.fineract.portfolio.savings.data.SavingsAccountTransactionDataValidator(
                new org.apache.fineract.infrastructure.core.serialization.FromJsonHelper(),
                mock(org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService.class));
        assertThatThrownBy(() -> validator.validate(validationCommand("")))
                .isInstanceOf(org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException.class);
        assertThatThrownBy(() -> validator.validate(validationCommand(",\"paymentTypeId\":0"), 5L))
                .isInstanceOf(org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException.class);
    }

    @Test
    void inheritedAndOriginalMethodsKeepReceiptDetailsUnlessExplicitlyChanged() {
        var original = PaymentDetail.instance(cash, "account", "check", "routing", "receipt", "bank");
        var command = mock(JsonCommand.class);
        var copy = PaymentDetail.generatePaymentDetail(cash, command, new HashMap<>(), original);
        assertThat(copy.getCheckNumber()).isEqualTo("check");
        assertThat(copy.getReceiptNumber()).isEqualTo("receipt");
        when(command.parameterExists("receiptNumber")).thenReturn(true);
        when(command.stringValueOfParameterNamed("receiptNumber")).thenReturn("replacement");
        copy = PaymentDetail.generatePaymentDetail(cash, command, new HashMap<>(), original);
        assertThat(copy.getCheckNumber()).isEqualTo("check");
        assertThat(copy.getReceiptNumber()).isEqualTo("replacement");
        assertThat(PaymentDetail.generatePaymentDetail(internal, command, new HashMap<>(), original).getCheckNumber()).isNull();
    }

    private DepositAccountDomainServiceJpa closureService() {
        var service = mock(DepositAccountDomainServiceJpa.class, CALLS_REAL_METHODS);
        for (var field : DepositAccountDomainServiceJpa.class.getDeclaredFields()) {
            if (!java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                org.springframework.test.util.ReflectionTestUtils.setField(service, field.getName(), mock(field.getType()));
            }
        }
        doReturn(mock(SavingsAccountTransaction.class)).when(service).handleWithdrawal(any(), any(), any(), any(), any(), anyBoolean(),
                anyBoolean());
        return service;
    }

    private FixedDepositAccount closingAccount() {
        var term = mock(FixedDepositAccount.class);
        when(term.savingsProduct()).thenReturn(product);
        when(term.getCurrency()).thenReturn(new MonetaryCurrency("USD", 2, 1));
        when(term.getAccountBalance()).thenReturn(new BigDecimal("105"));
        when(term.getDepositAmount()).thenReturn(new BigDecimal("100"));
        when(term.reInvest(any())).thenReturn(mock(FixedDepositAccount.class));
        return term;
    }

    @Test
    void automaticPrincipalRenewalUsesReinvestmentMethodRatherThanCashWithdrawalDefault() {
        var service = closureService();
        var term = closingAccount();
        service.handleFDAccountMaturityClosure(term, null, mock(org.apache.fineract.useradministration.domain.AppUser.class),
                java.time.format.DateTimeFormatter.ISO_LOCAL_DATE, date, 400, null, null, new HashMap<>(), false);
        var detail = org.mockito.ArgumentCaptor.forClass(PaymentDetail.class);
        verify(service).handleWithdrawal(eq(term), any(), eq(date), eq(new BigDecimal("100")), detail.capture(), eq(false), eq(false));
        assertThat(detail.getValue().getPaymentType()).isSameAs(internal);
    }

    @Test
    void manualRenewalKeepsReceiptAndUsesReinvestmentMethodRatherThanCashWithdrawalDefault() {
        var service = closureService();
        var term = closingAccount();
        var command = mock(JsonCommand.class);
        when(command.extractLocale()).thenReturn(Locale.ENGLISH);
        when(command.dateFormat()).thenReturn("yyyy-MM-dd");
        when(command.localDateValueOfParameterNamed("closedOnDate")).thenReturn(date);
        when(command.integerValueOfParameterNamed("onAccountClosureId")).thenReturn(300);
        when(command.stringValueOfParameterNamed("receiptNumber")).thenReturn("renewal-reference");
        service.handleFDAccountClosure(term, null, mock(org.apache.fineract.useradministration.domain.AppUser.class), command,
                new HashMap<>());
        var detail = org.mockito.ArgumentCaptor.forClass(PaymentDetail.class);
        verify(service).handleWithdrawal(eq(term), any(), eq(date), eq(new BigDecimal("105")), detail.capture(), eq(false), eq(false));
        assertThat(detail.getValue().getPaymentType()).isSameAs(internal);
        assertThat(detail.getValue().getReceiptNumber()).isEqualTo("renewal-reference");
    }
}
