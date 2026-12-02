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

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.apache.fineract.infrastructure.core.domain.AbstractPersistableCustom;

@Entity
@Table(name = "m_loan_recovery_receipt")
@Getter
@Setter
@NoArgsConstructor
public class LoanRecoveryReceipt extends AbstractPersistableCustom<Long> {

    @Version
    private Long version;
    @Column(name = "loan_id", nullable = false)
    private Long loanId;
    @Column(name = "native_disbursal_transaction_id", nullable = false)
    private Long nativeDisbursalTransactionId;
    @Column(name = "native_attempt_transaction_id", nullable = false)
    private Long nativeAttemptTransactionId;
    @Column(name = "office_id", nullable = false)
    private Long officeId;
    @Column(name = "currency_code", nullable = false)
    private String currencyCode;
    @Column(name = "receipt_date", nullable = false)
    private LocalDate receiptDate;
    @Column(name = "amount", nullable = false, precision = 19, scale = 6)
    private BigDecimal amount;
    @Column(name = "consumed_amount", nullable = false, precision = 19, scale = 6)
    private BigDecimal consumedAmount = BigDecimal.ZERO;
    @Column(name = "instrument", nullable = false)
    private String instrument;
    @Column(name = "status", nullable = false)
    private String status;
    @Column(name = "cashier_id")
    private Long cashierId;
    @Column(name = "bank_account_id")
    private Long bankAccountId;
    @Column(name = "asset_account_id")
    private Long assetAccountId;
    @Column(name = "clearing_account_id")
    private Long clearingAccountId;
    @Column(name = "receipt_reference", nullable = false)
    private String reference;
    @Column(name = "note", nullable = false, length = 1000)
    private String note;
    @Column(name = "external_id", nullable = false, unique = true)
    private String externalId;
    @Column(name = "created_by", nullable = false)
    private Long createdBy;
    @Column(name = "cashier_transaction_id")
    private Long cashierTransactionId;
    @Column(name = "voucher_id")
    private Long voucherId;
    @Column(name = "journal_transaction_id")
    private String journalTransactionId;

    public BigDecimal remaining() {
        return amount.subtract(consumedAmount);
    }

    public boolean received() {
        return "RECEIVED".equals(status) || "CONFIRMED".equals(status);
    }
}
