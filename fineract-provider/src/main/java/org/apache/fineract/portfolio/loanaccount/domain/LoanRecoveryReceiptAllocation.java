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
@Table(name = "m_loan_recovery_receipt_allocation")
@Getter
@Setter
@NoArgsConstructor
public class LoanRecoveryReceiptAllocation extends AbstractPersistableCustom<Long> {

    @Column(name = "receipt_id", nullable = false)
    private Long receiptId;
    @Column(name = "native_disbursal_transaction_id", nullable = false)
    private Long nativeDisbursalTransactionId;
    @Column(name = "undo_hash", nullable = false)
    private String undoHash;
    @Column(name = "undo_date", nullable = false)
    private LocalDate undoDate;
    @Column(name = "amount", nullable = false, precision = 19, scale = 6)
    private BigDecimal amount;
    @Column(name = "fund_source_account_id", nullable = false)
    private Long fundSourceAccountId;
    @Column(name = "voucher_id", nullable = false)
    private Long voucherId;
    @Column(name = "debit_journal_id", nullable = false)
    private Long debitJournalId;
    @Column(name = "credit_journal_id", nullable = false)
    private Long creditJournalId;
    @Column(name = "created_by", nullable = false)
    private Long createdBy;
}
