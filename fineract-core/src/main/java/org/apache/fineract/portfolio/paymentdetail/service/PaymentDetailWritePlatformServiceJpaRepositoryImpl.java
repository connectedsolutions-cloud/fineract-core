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
package org.apache.fineract.portfolio.paymentdetail.service;

import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.portfolio.paymentdetail.PaymentDetailConstants;
import org.apache.fineract.portfolio.paymentdetail.domain.PaymentDetail;
import org.apache.fineract.portfolio.paymentdetail.domain.PaymentDetailRepository;
import org.apache.fineract.portfolio.paymenttype.domain.PaymentType;
import org.apache.fineract.portfolio.paymenttype.domain.PaymentTypeRepositoryWrapper;
import org.springframework.transaction.annotation.Transactional;

@RequiredArgsConstructor
public class PaymentDetailWritePlatformServiceJpaRepositoryImpl implements PaymentDetailWritePlatformService {

    private final PaymentDetailRepository paymentDetailRepository;
    private final PaymentDefaultsService paymentDefaults;
    // private final CodeValueRepositoryWrapper codeValueRepositoryWrapper;
    private final PaymentTypeRepositoryWrapper paymentTyperepositoryWrapper;

    @Override
    public PaymentDetail createPaymentDetail(final JsonCommand command, final Map<String, Object> changes) {
        final Long paymentTypeId = command.longValueOfParameterNamed(PaymentDetailConstants.paymentTypeParamName);
        if (paymentTypeId == null) {
            return null;
        }

        final PaymentType paymentType = this.paymentTyperepositoryWrapper.findOneWithNotFoundDetection(paymentTypeId);
        final PaymentDetail paymentDetail = PaymentDetail.generatePaymentDetail(paymentType, command, changes);
        return paymentDetail;

    }

    @Override
    @Transactional
    public PaymentDetail persistPaymentDetail(final PaymentDetail paymentDetail) {
        return this.paymentDetailRepository.saveAndFlush(paymentDetail);
    }

    @Override
    @Transactional
    public PaymentDetail createAndPersistPaymentDetail(final JsonCommand command, final Map<String, Object> changes) {
        return createAndPersistPaymentDetail(command, changes, null);
    }

    @Override
    @Transactional
    public PaymentDetail createAndPersistPaymentDetail(JsonCommand command, Map<String, Object> changes, PaymentDetail inherited) {
        PaymentDetail requested = createPaymentDetail(command, changes);
        if (requested == null && inherited == null) return null;
        var method = requested == null ? inherited.getPaymentType() : requested.getPaymentType();
        return persistPaymentDetail(PaymentDetail.generatePaymentDetail(method, command, changes, inherited));
    }

    @Override
    @Transactional
    public PaymentDetail defaultPaymentDetail(String operation) {
        return PaymentDefaultsContext.isSuppressed() ? null : persistPaymentDetail(paymentDefaults.detail(operation));
    }

    @Override
    @Transactional
    public PaymentDetail createAndPersistPaymentDetailOrDefault(JsonCommand command, Map<String, Object> changes, String operation) {
        PaymentDetail detail = createPaymentDetail(command, changes);
        if (detail == null && !PaymentDefaultsContext.isSuppressed()) {
            detail = PaymentDetail.generatePaymentDetail(paymentDefaults.detail(operation).getPaymentType(), command, changes);
            changes.put("paymentTypeId", detail.getPaymentType().getId());
        }
        return detail == null ? null : persistPaymentDetail(detail);
    }
}
