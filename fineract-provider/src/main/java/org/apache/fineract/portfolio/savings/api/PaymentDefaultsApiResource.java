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
package org.apache.fineract.portfolio.savings.api;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.paymentdetail.service.PaymentDefaultsService;
import org.apache.fineract.portfolio.paymenttype.domain.PaymentType;
import org.apache.fineract.portfolio.paymenttype.domain.PaymentTypeRepositoryWrapper;
import org.apache.fineract.portfolio.savings.domain.FixedDepositProduct;
import org.apache.fineract.portfolio.savings.domain.RecurringDepositProduct;
import org.apache.fineract.portfolio.savings.domain.SavingsProductRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@Path("/v1/paymenttypedefaults")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RequiredArgsConstructor
public class PaymentDefaultsApiResource {

    private final PlatformSecurityContext security;
    private final PaymentDefaultsService defaults;
    private final SavingsProductRepository products;
    private final JdbcTemplate jdbc;
    private final PaymentTypeRepositoryWrapper paymentTypes;
    private final org.apache.fineract.portfolio.paymenttype.service.PaymentTypeReadPlatformService paymentTypeRead;

    public record Entry(String operation, Long paymentTypeId, String name, Boolean isCashPayment, boolean inherited) {
    }

    public record Change(String operation, Long paymentTypeId) {
    }

    @GET
    @Transactional(readOnly = true)
    public List<Entry> read(@QueryParam("productId") Long productId, @QueryParam("accountId") Long accountId) {
        if (accountId != null) {
            var account = jdbc.queryForMap("SELECT product_id,deposit_type_enum FROM m_savings_account WHERE id=?", accountId);
            int type = ((Number) account.get("deposit_type_enum")).intValue();
            security.authenticatedUser().validateHasReadPermission(
                    type == 200 ? "FIXEDDEPOSITACCOUNT" : type == 300 ? "RECURRINGDEPOSITACCOUNT" : "SAVINGSACCOUNT");
            productId = ((Number) account.get("product_id")).longValue();
        }
        authorizeOptionsRead();
        Map<String, PaymentType> overrides = productId == null ? Map.of()
                : products.findById(productId).orElseThrow(NotFoundException::new).paymentDefaults();
        var profile = defaults.profile();
        final Long resolvedProductId = productId;
        return (productId == null ? PaymentDefaultsService.OPERATIONS : PaymentDefaultsService.PRODUCT_OPERATIONS).stream().sorted()
                .map(operation -> {
                    PaymentType method = overrides.getOrDefault(operation, profile.method(operation));
                    return new Entry(operation, method.getId(), method.getName(), method.getIsCashPayment(),
                            resolvedProductId != null && !overrides.containsKey(operation));
                }).toList();
    }

    private void authorizeOptionsRead() {
        security.authenticatedUser().validateHasPermissionTo("READ_PAYMENT_DEFAULTS",
                java.util.List.of("READ_PAYMENTTYPE", "READ_SAVINGSACCOUNT", "READ_FIXEDDEPOSITACCOUNT", "READ_RECURRINGDEPOSITACCOUNT",
                        "READ_LOAN", "READ_CLIENT", "READ_SAVINGSPRODUCT", "READ_FIXEDDEPOSITPRODUCT", "READ_RECURRINGDEPOSITPRODUCT",
                        "ALL_FUNCTIONS_READ"));
    }

    @GET
    @Path("methods")
    public java.util.List<org.apache.fineract.portfolio.paymenttype.data.PaymentTypeData> methods() {
        authorizeOptionsRead();
        return paymentTypeRead.retrieveAllPaymentTypes();
    }

    @PUT
    @Transactional
    public List<Entry> update(@QueryParam("productId") Long productId, Change change) {
        var user = security.authenticatedUser();
        if (productId == null)
            user.validateHasPermissionTo("UPDATE_PAYMENTTYPE");
        else {
            var product = products.findById(productId).orElseThrow(NotFoundException::new);
            user.validateHasPermissionTo(product instanceof FixedDepositProduct ? "UPDATE_FIXEDDEPOSITPRODUCT"
                    : product instanceof RecurringDepositProduct ? "UPDATE_RECURRINGDEPOSITPRODUCT" : "UPDATE_SAVINGSPRODUCT");
        }
        var operations = productId == null ? PaymentDefaultsService.OPERATIONS : PaymentDefaultsService.PRODUCT_OPERATIONS;
        if (change == null || change.operation() == null || !operations.contains(change.operation())) {
            throw new BadRequestException("Unknown payment operation");
        }
        if (productId == null && change.paymentTypeId() == null) throw new BadRequestException("Tenant payment default is required");
        PaymentType method = change.paymentTypeId() == null ? null : paymentTypes.findOneWithNotFoundDetection(change.paymentTypeId());
        if (method != null && method.getIsCashPayment() == null)
            throw new BadRequestException("Classify the payment method as cash or noncash before using it as a default");
        if (productId == null)
            defaults.profile().setMethod(change.operation(), method);
        else
            products.findById(productId).orElseThrow(NotFoundException::new).setPaymentDefault(change.operation(), method);
        return read(productId, null);
    }
}
