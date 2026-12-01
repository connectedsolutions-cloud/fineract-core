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

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import java.math.BigDecimal;
import lombok.Getter;
import lombok.Setter;

/** Exact owned amount of an immutable original line; a shared cash line can have several allocations. */
@Embeddable
@Getter
@Setter
public class LoanCommitteeFundingEntry {

    @Column(name = "journal_entry_id", nullable = false)
    private Long journalEntryId;
    @Column(nullable = false)
    private String stage;
    @Column(nullable = false)
    private BigDecimal amount;
    @Column(name = "reversal_journal_entry_id")
    private Long reversalJournalEntryId;
    @Column(name = "whole_line", nullable = false)
    private boolean wholeLine;

    public LoanCommitteeFundingEntry() {}

    public LoanCommitteeFundingEntry(Long id, String stage, BigDecimal amount, boolean wholeLine) {
        this.journalEntryId = id;
        this.stage = stage;
        this.amount = amount;
        this.wholeLine = wholeLine;
    }
}
