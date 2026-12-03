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
package org.apache.fineract.portfolio.comite.domain;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Set;
import lombok.Getter;
import lombok.Setter;
import org.apache.fineract.infrastructure.core.domain.AbstractPersistableCustom;

@Entity
@Table(name = "m_loan_committee_funding")
@Getter
@Setter
public class LoanCommitteeFundingOperation extends AbstractPersistableCustom<Long> {

    @Version
    private Long version;
    @Column(name = "office_id", nullable = false)
    private Long officeId;
    @Column(name = "loan_id", nullable = false)
    private Long loanId;
    @Column(name = "session_id", nullable = false)
    private Long sessionId;
    @Column(name = "schedule_before", columnDefinition = "text")
    private String scheduleBefore;
    @Column(name = "schedule_after", columnDefinition = "text")
    private String scheduleAfter;
    @Column(name = "operation_date", nullable = false)
    private LocalDate operationDate;
    @Column(name = "ready_date")
    private LocalDate readyDate;
    @Column(name = "currency_code", nullable = false)
    private String currencyCode;
    @Column(nullable = false)
    private BigDecimal amount;
    @Column(nullable = false)
    private String readiness = "PREPARED";
    @Column(nullable = false)
    private boolean reversed;
    @Column(name = "reversal_date")
    private LocalDate reversalDate;
    @Column(name = "external_id")
    private String externalId;
    private String destination;
    @Column(name = "receipt_reference")
    private String receiptReference;
    @Column(name = "bank_reference")
    private String bankReference;
    @Column(name = "funding_movement_id")
    private Long fundingMovementId;
    @Column(name = "funding_transaction_id")
    private String fundingTransactionId;
    @Column(name = "funding_ref_num")
    private String fundingRefNum;
    @Column(name = "funding_date")
    private LocalDate fundingDate;
    @Column(name = "cashier_id")
    private Long cashierId;
    @Column(name = "cashier_receipt_id")
    private Long cashierReceiptId;
    @Column(name = "cashier_return_id")
    private Long cashierReturnId;
    @Column(name = "destination_bank_id")
    private Long destinationBankId;
    @Column(name = "bank_movement_id")
    private Long bankMovementId;
    @Column(name = "voucher_id")
    private Long voucherId;
    @Column(name = "created_by")
    private Long createdBy;
    @Column(name = "reversed_by")
    private Long reversedBy;
    private String note;
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "m_loan_committee_funding_transaction", joinColumns = @JoinColumn(name = "operation_id"))
    @Column(name = "transaction_id")
    private Set<Long> transactionIds = new HashSet<>();
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "m_loan_committee_funding_entry", joinColumns = @JoinColumn(name = "operation_id"))
    private Set<LoanCommitteeFundingEntry> entries = new HashSet<>();
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "m_loan_committee_cash_disbursal", joinColumns = @JoinColumn(name = "operation_id"))
    @Column(name = "transaction_id")
    private Set<Long> cashDisbursalTransactionIds = new HashSet<>();

}
