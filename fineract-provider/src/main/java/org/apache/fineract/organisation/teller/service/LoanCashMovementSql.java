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

/** Shared loan cash projection for the teller journal, summary and close audit. Aliases are internal constants. */
final class LoanCashMovementSql {

    private LoanCashMovementSql() {}

    static String preparation(String tx) {
        return "EXISTS (SELECT 1 FROM m_loan_committee_funding_transaction committee_tx WHERE committee_tx.transaction_id=" + tx + ".id)";
    }

    static String cashOnly(String tx, String enumAlias) {
        // Preparation charge payments and repayment-at-disbursement are deductions, not physical receipts.
        return " AND NOT " + preparation(tx) + " AND " + enumAlias
                + ".enum_value IN ('REPAYMENT','RECOVERY_REPAYMENT','DISBURSEMENT','CHARGE_PAYMENT','REFUND','REFUND_FOR_ACTIVE_LOAN','CREDIT_BALANCE_REFUND','PAYOUT_REFUND','MERCHANT_ISSUED_REFUND') "
                + refundEligibility(tx, enumAlias);
    }

    /** Newly covered refund types must never acquire historical staff-inferred custody. */
    static String refundEligibility(String tx, String e) {
        return " AND (" + e
                + ".enum_value NOT IN ('REFUND','REFUND_FOR_ACTIVE_LOAN','CREDIT_BALANCE_REFUND','PAYOUT_REFUND','MERCHANT_ISSUED_REFUND') OR ("
                + tx
                + ".cashier_routing_evaluated=TRUE AND EXISTS (SELECT 1 FROM m_loan_cashier_movement refund_movement WHERE refund_movement.transaction_id="
                + tx + ".id))) ";
    }

    static String funded(String tx) {
        return "EXISTS (SELECT 1 FROM m_loan_committee_funding funding WHERE funding.loan_id=" + tx + ".loan_id "
                + "AND funding.cashier_id=" + tx + ".cashier_id AND funding.cashier_receipt_id IS NOT NULL " + "AND funding.ready_date <= "
                + tx + ".transaction_date AND funding.reversed=FALSE)";
    }

    static String amount(String tx, String enumAlias) {
        // The allocation is the net cash funded, including the withholding of charge tax.
        return "COALESCE((SELECT movement.amount FROM m_loan_cashier_movement movement WHERE movement.transaction_id=" + tx
                + ".id), CASE WHEN " + enumAlias + ".enum_value='DISBURSEMENT' THEN COALESCE((SELECT funding.amount "
                + "FROM m_loan_committee_funding funding WHERE funding.loan_id=" + tx + ".loan_id " + "AND funding.cashier_id=" + tx
                + ".cashier_id AND funding.cashier_receipt_id IS NOT NULL " + "AND funding.ready_date <= " + tx
                + ".transaction_date AND funding.reversed=FALSE " + "ORDER BY funding.id DESC LIMIT 1), " + tx + ".amount) ELSE " + tx
                + ".amount END)";
    }
}
