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
package org.apache.fineract.portfolio.loanaccount.service;

import java.time.format.DateTimeFormatter;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.core.service.database.DatabaseSpecificSQLGenerator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class LoanProvisionHoldService {

    private static final DateTimeFormatter DATE = DateUtils.DEFAULT_DATE_FORMATTER;

    private final JdbcTemplate jdbcTemplate;
    private final DatabaseSpecificSQLGenerator sqlGenerator;

    public void capture(final Long loanId, final java.time.LocalDate asOf) {
        release(loanId);
        final String asOfAge = "GREATEST(" + sqlGenerator.dateDiff("?", "sch.duedate") + ",0)";
        final String sql = "select (CASE WHEN loan.loan_type_enum=1 THEN mclient.office_id ELSE mgroup.office_id END) as office_id, "
                + "loan.product_id, loan.currency_code, " + asOfAge + " as overdue_in_days, pcd.category_id, pcd.provision_percentage, "
                + "loan.total_outstanding_derived as outstanding_balance, pcd.liability_account, pcd.expense_account, pcd.criteria_id "
                + "from m_loan_repayment_schedule sch LEFT JOIN m_loan loan on sch.loan_id = loan.id "
                + "JOIN m_loanproduct_provisioning_mapping lpm on lpm.product_id = loan.product_id "
                + "JOIN m_provisioning_criteria_definition pcd on pcd.criteria_id = lpm.criteria_id and (pcd.min_age <= " + asOfAge
                + " and " + asOfAge + " <= pcd.max_age) and pcd.criteria_id is not null "
                + "LEFT JOIN m_client mclient ON mclient.id = loan.client_id LEFT JOIN m_group mgroup ON mgroup.id = loan.group_id "
                + "where loan.id = ? and loan.loan_status_id=300 and sch.duedate = "
                + "(select MIN(sch1.duedate) from m_loan_repayment_schedule sch1 where sch1.loan_id=loan.id and sch1.completed_derived=false)";
        final String formatted = DATE.format(asOf);
        final List<Object[]> rows = this.jdbcTemplate.query(sql,
                (rs, rowNum) -> new Object[] { rs.getLong("office_id"), rs.getLong("product_id"), rs.getString("currency_code"),
                        rs.getLong("overdue_in_days"), rs.getLong("category_id"), rs.getBigDecimal("provision_percentage"),
                        rs.getBigDecimal("outstanding_balance"), rs.getLong("liability_account"), rs.getLong("expense_account"),
                        rs.getLong("criteria_id") },
                formatted, formatted, formatted, loanId);
        for (final Object[] row : rows) {
            this.jdbcTemplate.update(
                    "insert into m_loan_provision_hold (loan_id, office_id, product_id, currency_code, overdue_in_days, category_id, "
                            + "provision_percentage, outstanding_balance, liability_account, expense_account, criteria_id) "
                            + "values (?,?,?,?,?,?,?,?,?,?,?)",
                    loanId, row[0], row[1], row[2], row[3], row[4], row[5], row[6], row[7], row[8], row[9]);
        }
    }

    public void release(final Long loanId) {
        this.jdbcTemplate.update("delete from m_loan_provision_hold where loan_id = ?", loanId);
    }
}
