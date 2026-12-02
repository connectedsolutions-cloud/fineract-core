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
package org.apache.fineract.accounting.financialactivityaccount.serialization;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.apache.fineract.accounting.common.AccountingConstants.FinancialActivity;
import org.apache.fineract.accounting.glaccount.domain.GLAccountType;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.junit.jupiter.api.Test;

class FinancialActivityRecoveryMappingTest {

    private final FinancialActivityAccountDataValidator validator = new FinancialActivityAccountDataValidator(new FromJsonHelper());

    @Test
    void recoveryClearingCanBeConfiguredThroughCreateAndUpdateApis() {
        String json = "{\"financialActivityId\":203,\"glAccountId\":42}";
        assertDoesNotThrow(() -> validator.validateForCreate(json));
        assertDoesNotThrow(() -> validator.validateForUpdate(json));
    }

    @Test
    void recoveryClearingTemplateRequiresLiabilityAccounts() {
        assertEquals(GLAccountType.LIABILITY, FinancialActivity.toFinancialActivityData(203).getMappedGLAccountType());
    }

    @Test
    void addingRecoveryRoleDoesNotPermitUnknownFinancialActivities() {
        String json = "{\"financialActivityId\":999,\"glAccountId\":42}";
        assertThrows(PlatformApiDataValidationException.class, () -> validator.validateForCreate(json));
        assertThrows(PlatformApiDataValidationException.class, () -> validator.validateForUpdate(json));
    }
}
