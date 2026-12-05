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
package org.apache.fineract.portfolio.paymentdetail.domain;

import jakarta.persistence.*;
import java.util.HashSet;
import java.util.Set;
import lombok.Getter;
import org.apache.fineract.portfolio.paymenttype.domain.PaymentType;

@Entity
@Cacheable(false)
@Table(name = "m_payment_defaults_profile")
@Getter
public class PaymentDefaultsProfile {

    @Id
    private Long id;
    @OneToMany(mappedBy = "profile", fetch = FetchType.EAGER, cascade = CascadeType.ALL, orphanRemoval = true)
    private Set<PaymentDefaultMethod> methods = new HashSet<>();

    public void setMethod(String operation, PaymentType method) {
        var existing = methods.stream().filter(row -> operation.equals(row.operation())).findFirst();
        if (method == null)
            existing.ifPresent(methods::remove);
        else if (existing.isPresent())
            existing.get().setMethod(method);
        else
            methods.add(new PaymentDefaultMethod(this, operation, method));
    }

    public PaymentType method(String operation) {
        return methods.stream().filter(row -> operation.equals(row.operation())).findFirst().map(PaymentDefaultMethod::method)
                .orElseThrow(() -> new IllegalStateException("Payment default is not configured: " + operation));
    }
}
