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
package org.apache.fineract.organisation.teller.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ConfiguredCashProductAuditTest {

    @Test
    void noncashDefaultsDoNotChangePhysicalCash() {
        for (String operation : new String[] { "Interest Posting", "Annual Fee", "Waive Charge", "Pay Charge", "Overdraft Interest" }) {
            assertThat(CashierCashAuditServiceImpl.classifyProduct("SAVINGS", operation, true, false, false)).isEqualTo("NON_CASH");
        }
    }

    @Test
    void explicitlyCashConfiguredEventsAgreeWithJournalDirections() {
        assertThat(CashierCashAuditServiceImpl.classifyProduct("SAVINGS", "Interest Posting", true, true, false)).isEqualTo("CASH_OUT");
        assertThat(CashierCashAuditServiceImpl.classifyProduct("SAVINGS", "Annual Fee", true, true, false)).isEqualTo("CASH_IN");
        assertThat(CashierCashAuditServiceImpl.classifyProduct("SAVINGS", "Withdrawal Fee", true, true, false)).isEqualTo("CASH_IN");
        assertThat(CashierCashAuditServiceImpl.classifyProduct("CLIENT", "WAIVE_CHARGE", true, true, false)).isEqualTo("CASH_OUT");
    }
}
