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
package org.apache.fineract.portfolio.loanaccount.service;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.lang.reflect.Constructor;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Optional;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.portfolio.client.domain.Client;
import org.apache.fineract.portfolio.client.domain.ClientRepositoryWrapper;
import org.apache.fineract.portfolio.loanaccount.api.LoanApiConstants;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProduct;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProductRepository;
import org.apache.fineract.portfolio.paymenttype.domain.PaymentType;
import org.apache.fineract.portfolio.paymenttype.domain.PaymentTypeRepositoryWrapper;
import org.apache.fineract.portfolio.paymenttype.exception.PaymentTypeNotFoundException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;

class LoanAssemblerDisbursalMethodTest {

    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4, 5, 6, 7, 8})
    void creationRetainsEveryConfiguredMethodFromTheJsonRequest(Long methodId) throws Exception {
        assembleWithMethod(methodId);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 999999})
    void unknownPaymentMethodCannotBeSaved(Long methodId) throws Exception {
        assembleWithMethod(methodId, true);
    }

    @Test
    void creationWithoutMethodDoesNotInventCash() throws Exception {
        assembleWithMethod(null);
    }

    private void assembleWithMethod(Long methodId) throws Exception {
        assembleWithMethod(methodId, false);
    }

    private void assembleWithMethod(Long methodId, boolean invalid) throws Exception {
        Constructor<?> constructor = LoanAssemblerImpl.class.getConstructors()[0];
        FromJsonHelper json = new FromJsonHelper();
        Object[] dependencies = Arrays.stream(constructor.getParameterTypes())
                .map(type -> type == FromJsonHelper.class ? json : mock(type, RETURNS_DEEP_STUBS)).toArray();
        LoanAssemblerImpl assembler = (LoanAssemblerImpl) constructor.newInstance(dependencies);
        LoanProductRepository products = (LoanProductRepository) ReflectionTestUtils.getField(assembler, "loanProductRepository");
        ClientRepositoryWrapper clients = (ClientRepositoryWrapper) ReflectionTestUtils.getField(assembler, "clientRepository");
        PaymentTypeRepositoryWrapper paymentTypes = (PaymentTypeRepositoryWrapper) ReflectionTestUtils.getField(assembler,
                "paymentTypeRepository");
        LoanChargeService charges = (LoanChargeService) ReflectionTestUtils.getField(assembler, "loanChargeService");
        LoanProduct product = mock(LoanProduct.class, RETURNS_DEEP_STUBS);
        when(products.findById(1L)).thenReturn(Optional.of(product));
        when(product.getTransactionProcessingStrategyCode()).thenReturn("mifos-standard-strategy");
        when(clients.findOneWithNotFoundDetection(1046L)).thenReturn(mock(Client.class, RETURNS_DEEP_STUBS));
        when(charges.deriveSumTotalChargesDueAtDisbursementForNetDisbursal(any(), any())).thenReturn(BigDecimal.ZERO);
        PaymentType method = methodId == null ? null : mock(PaymentType.class);
        if (methodId != null) {
            if (invalid) {
                when(paymentTypes.findOneWithNotFoundDetection(methodId)).thenThrow(new PaymentTypeNotFoundException(methodId));
            } else {
                when(paymentTypes.findOneWithNotFoundDetection(methodId)).thenReturn(method);
            }
        }
        var payload = json.parse("""
                {"clientId":1046,"productId":1,"loanType":"individual","submittedOnDate":"2026-12-02",
                "dateFormat":"yyyy-MM-dd","locale":"en"}
                """).getAsJsonObject();
        if (methodId != null) {
            payload.addProperty(LoanApiConstants.disbursalMethodPaymentTypeIdParameterName, methodId);
        }
        JsonCommand command = JsonCommand.fromJsonElement(null, payload, json);
        Loan loan = mock(Loan.class);
        when(loan.getLoanProduct()).thenReturn(product);
        when(loan.getApprovedPrincipal()).thenReturn(new BigDecimal("500"));
        try (MockedStatic<Loan> factory = mockStatic(Loan.class, invocation -> loan)) {
            if (invalid) {
                assertThrows(PaymentTypeNotFoundException.class, () -> assembler.assembleFrom(command));
                verify(loan, never()).setDisbursalMethodPaymentType(any());
            } else {
                assertSame(loan, assembler.assembleFrom(command));
                verify(loan).setDisbursalMethodPaymentType(method);
            }
        }
        if (methodId == null) {
            verifyNoInteractions(paymentTypes);
        } else {
            verify(paymentTypes).findOneWithNotFoundDetection(methodId);
        }
    }
}
