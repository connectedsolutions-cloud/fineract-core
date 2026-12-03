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

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class LoanCashMovementSqlTest {

    @Test
    void cashJournalAndTotalsExcludeWithholdingButRetainRealFeesAndNetPayout() {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:committee_cash;MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE m_loan_committee_funding_transaction (transaction_id BIGINT)");
        jdbc.execute(
                "CREATE TABLE m_loan_committee_funding (id BIGINT, loan_id BIGINT, cashier_id BIGINT, cashier_receipt_id BIGINT, ready_date DATE, reversed BOOLEAN, amount NUMERIC(19,6))");
        jdbc.execute(
                "CREATE TABLE tx (id BIGINT, loan_id BIGINT, cashier_id BIGINT, transaction_date DATE, amount NUMERIC(19,6), enum_value VARCHAR(80))");
        jdbc.execute("INSERT INTO m_loan_committee_funding_transaction VALUES (1),(2)");
        jdbc.execute("INSERT INTO m_loan_committee_funding VALUES (5,542,6,100,DATE '2026-12-03',FALSE,480.22)");
        jdbc.execute(
                "INSERT INTO tx VALUES (1,542,NULL,DATE '2026-12-03',17.50,'CHARGE_PAYMENT'),(2,543,NULL,DATE '2026-12-03',24.50,'CHARGE_PAYMENT'),(3,99,6,DATE '2026-12-03',10,'CHARGE_PAYMENT'),(4,542,6,DATE '2026-12-03',500,'DISBURSEMENT'),(5,99,6,DATE '2026-12-03',15,'REPAYMENT_AT_DISBURSEMENT'),(6,99,6,DATE '2026-12-03',30,'WAIVE_CHARGES')");
        List<Long> ids = jdbc.queryForList("SELECT tx.id FROM tx WHERE 1=1 " + LoanCashMovementSql.cashOnly("tx", "tx") + "ORDER BY tx.id",
                Long.class);
        assertEquals(List.of(3L, 4L), ids);
        BigDecimal amount = jdbc.queryForObject("SELECT " + LoanCashMovementSql.amount("tx", "tx") + " FROM tx WHERE id=4",
                BigDecimal.class);
        assertEquals(0, new BigDecimal("480.22").compareTo(amount));
        BigDecimal fee = jdbc.queryForObject("SELECT " + LoanCashMovementSql.amount("tx", "tx") + " FROM tx WHERE id=3", BigDecimal.class);
        assertEquals(0, new BigDecimal("10").compareTo(fee));
        assertEquals(Boolean.TRUE,
                jdbc.queryForObject("SELECT " + LoanCashMovementSql.preparation("tx") + " FROM tx WHERE id=1", Boolean.class));
    }

    @Test
    void auditMarksWithheldFeesNonCashAndProvenNetPayoutAsOutward() {
        assertEquals("NON_CASH", CashierCashAuditServiceImpl.classifyCommitteeCash("CHARGE_PAYMENT", "CASH_IN", false, true, false, true));
        assertEquals("CASH_OUT", CashierCashAuditServiceImpl.classifyCommitteeCash("DISBURSEMENT", "UNVERIFIED", false, false, true, true));
        assertEquals("UNVERIFIED",
                CashierCashAuditServiceImpl.classifyCommitteeCash("DISBURSEMENT", "UNVERIFIED", false, false, true, null));
        assertEquals("REVERSED", CashierCashAuditServiceImpl.classifyCommitteeCash("DISBURSEMENT", "UNVERIFIED", true, false, true, true));
        assertEquals("CASH_IN", CashierCashAuditServiceImpl.classifyCommitteeCash("CHARGE_PAYMENT", "CASH_IN", false, false, false, true));
        assertEquals("NON_CASH", CashierCashAuditServiceImpl.classifyProduct("LOAN", "REPAYMENT_AT_DISBURSEMENT", true, true, false));
    }
}
