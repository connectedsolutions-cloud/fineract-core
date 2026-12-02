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
package org.apache.fineract.portfolio.comite.service;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * A loan is part of a comité once any session selection names it. Eligibility ({@code ready_for_comite}) is separate
 * and can still be cleared until that happens.
 */
public final class LoanComiteMembership {

    private static final String SELECTED_IN_SESSION = """
            SELECT EXISTS (
                SELECT 1
                FROM m_sesiones_comite s
                CROSS JOIN LATERAL jsonb_array_elements(s.selection) elem
                WHERE s.selection IS NOT NULL
                  AND jsonb_typeof(s.selection) = 'array'
                  AND elem->>'selected_id' = ?
            )
            """;

    private LoanComiteMembership() {}

    public static boolean containsLoan(final JdbcTemplate jdbcTemplate, final Long loanId) {
        if (loanId == null) {
            return false;
        }
        final Boolean found = jdbcTemplate.queryForObject(SELECTED_IN_SESSION, Boolean.class, String.valueOf(loanId));
        return Boolean.TRUE.equals(found);
    }
}
