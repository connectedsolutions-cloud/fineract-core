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
package org.apache.fineract.portfolio.loanaccount.domain;

import java.util.List;
import org.apache.fineract.portfolio.loanaccount.data.LoanAccountStatusHistoryData;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface LoanAccountStatusHistoryRepository extends JpaRepository<LoanAccountStatusHistory, Long> {

    @Query("""
            SELECT NEW org.apache.fineract.portfolio.loanaccount.data.LoanAccountStatusHistoryData(
                h.id, h.loan.id, h.status, h.action, h.effectiveDate, h.reason, h.createdBy,
                CASE
                    WHEN s.displayName IS NOT NULL AND TRIM(s.displayName) <> '' THEN s.displayName
                    WHEN u.lastname IS NOT NULL AND TRIM(u.lastname) <> '' THEN CONCAT(CONCAT(COALESCE(u.firstname, ''), ' '), u.lastname)
                    WHEN u.firstname IS NOT NULL AND TRIM(u.firstname) <> '' THEN u.firstname
                    ELSE u.username
                END,
                h.createdDate
            )
            FROM LoanAccountStatusHistory h
            LEFT JOIN AppUser u ON u.id = h.createdBy
            LEFT JOIN u.staff s
            WHERE h.loan.id = :loanId
            ORDER BY h.effectiveDate, h.id
            """)
    List<LoanAccountStatusHistoryData> findDataByLoanId(Long loanId);
}
