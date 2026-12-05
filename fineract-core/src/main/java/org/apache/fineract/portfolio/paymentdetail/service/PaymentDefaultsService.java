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

import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.portfolio.paymentdetail.domain.*;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class PaymentDefaultsService {

    public static final Set<String> OPERATIONS = Set.of("EXTERNAL", "DEPOSIT", "WITHDRAWAL", "INTEREST_POSTING", "WITHDRAWAL_FEE",
            "ANNUAL_FEE", "WAIVE_CHARGES", "PAY_CHARGE", "OVERDRAFT_INTEREST", "REINVESTMENT", "CLIENT_WAIVER", "INTERNAL_TRANSFER");
    public static final Set<String> PRODUCT_OPERATIONS = Set.of("DEPOSIT", "WITHDRAWAL", "INTEREST_POSTING", "WITHDRAWAL_FEE", "ANNUAL_FEE",
            "WAIVE_CHARGES", "PAY_CHARGE", "OVERDRAFT_INTEREST", "REINVESTMENT", "INTERNAL_TRANSFER");
    private final PaymentDefaultsProfileRepository profiles;

    public PaymentDefaultsProfile profile() {
        return profiles.findById(1L).orElseThrow(() -> new IllegalStateException("Tenant payment defaults migration is missing"));
    }

    public PaymentDetail detail(String operation) {
        return PaymentDetail.instance(profile().method(operation), null, null, null, null, null);
    }
}
