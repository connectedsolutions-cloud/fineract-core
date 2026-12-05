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

import jakarta.persistence.*;
import org.apache.fineract.portfolio.paymentdetail.domain.PaymentDefaultKey;
import org.apache.fineract.portfolio.paymenttype.domain.PaymentType;

@Entity
@Cacheable(false)
@Table(name = "m_savings_product_payment_default")
@IdClass(PaymentDefaultKey.class)
public class SavingsProductPaymentDefault {

    @Id
    @Column(name = "product_id")
    private Long ownerId;
    @Id
    @Column(name = "operation")
    private String operation;
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "product_id", insertable = false, updatable = false)
    private SavingsProduct product;
    @ManyToOne(optional = false)
    @JoinColumn(name = "payment_type_id", nullable = false)
    private PaymentType paymentType;

    protected SavingsProductPaymentDefault() {}

    public SavingsProductPaymentDefault(SavingsProduct product, String operation, PaymentType method) {
        this.product = product;
        this.ownerId = product.getId();
        this.operation = operation;
        this.paymentType = method;
    }

    public String operation() {
        return operation;
    }

    public PaymentType method() {
        return paymentType;
    }

    public void setMethod(PaymentType method) {
        this.paymentType = method;
    }
}
