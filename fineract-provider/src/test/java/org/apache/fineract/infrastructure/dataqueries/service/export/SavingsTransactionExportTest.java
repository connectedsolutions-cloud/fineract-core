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
package org.apache.fineract.infrastructure.dataqueries.service.export;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.dataqueries.data.GenericResultsetData;
import org.junit.jupiter.api.Test;

class SavingsTransactionExportTest {

    private Map<String, String> valid() {
        return new HashMap<>(Map.of("${accountNo}", "000000902", "${startDate}", "2026-12-05", "${endDate}", "2026-12-05"));
    }

    @Test
    void acceptsInclusiveSameDay() {
        assertDoesNotThrow(() -> SavingsTransactionExport.validate(valid()));
    }

    @Test
    void rejectsScopeOverride() {
        var p = valid();
        p.put("${currentUserHierarchy}", ".");
        assertThrows(GeneralPlatformDomainRuleException.class, () -> SavingsTransactionExport.validate(p));
    }

    @Test
    void rejectsUnsafeAccountAndInvalidDates() {
        for (String account : List.of("' OR 1=1", "", "123456789012345678901")) {
            var p = valid();
            p.put("${accountNo}", account);
            assertThrows(GeneralPlatformDomainRuleException.class, () -> SavingsTransactionExport.validate(p));
        }
        for (String date : List.of("2026-12-06", "2026-02-30", "05 December 2026")) {
            var p = valid();
            p.put("${startDate}", date);
            assertThrows(GeneralPlatformDomainRuleException.class, () -> SavingsTransactionExport.validate(p));
        }
    }

    @Test
    void rejectsMissingParameters() {
        var p = valid();
        p.remove("${endDate}");
        assertThrows(GeneralPlatformDomainRuleException.class, () -> SavingsTransactionExport.validate(p));
    }

    @Test
    void emptyRangeStillProducesPdf() {
        byte[] pdf = SavingsTransactionExport.pdf(new GenericResultsetData(List.of(), List.of()), valid());
        assertTrue(new String(pdf, 0, 5, StandardCharsets.US_ASCII).startsWith("%PDF-"));
        assertTrue(pdf.length > 500);
    }
}
