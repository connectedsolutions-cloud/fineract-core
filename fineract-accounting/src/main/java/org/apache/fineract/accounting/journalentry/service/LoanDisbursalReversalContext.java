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
package org.apache.fineract.accounting.journalentry.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Scoped to a reviewed undo command; never changes forward journal creation. */
public final class LoanDisbursalReversalContext implements AutoCloseable {

    private static final ThreadLocal<LoanDisbursalReversalContext> CURRENT = new ThreadLocal<>();

    public record RecoveryAllocation(Long receiptId, Long nativeDisbursalTransactionId, BigDecimal amount, Long fundSourceAccountId,
            String receiptReference, String instrument, LocalDate date) {
    }

    private List<RecoveryAllocation> recoveryAllocations = List.of();
    private Long recoveryProofId;
    private String undoHash;
    private final Long loanId;
    private final LocalDate date;
    private final Map<Long, Set<Long>> journalIds;
    private final Set<Long> previouslyReversed;
    private final Set<Long> selectedTransactions;
    private final Set<Long> handled = new HashSet<>();

    private LoanDisbursalReversalContext(Long loanId, LocalDate date, Set<Long> selectedTransactions, Map<Long, Set<Long>> journalIds,
            Set<Long> previouslyReversed) {
        if (CURRENT.get() != null) {
            throw new IllegalStateException("Nested loan disbursal reversal");
        }
        this.loanId = loanId;
        this.date = date;
        this.selectedTransactions = Set.copyOf(selectedTransactions);
        this.journalIds = journalIds.entrySet().stream()
                .collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> Set.copyOf(e.getValue())));
        this.previouslyReversed = Set.copyOf(previouslyReversed);
        CURRENT.set(this);
    }

    public static LoanDisbursalReversalContext open(Long loanId, LocalDate date, Set<Long> transactionIds, Map<Long, Set<Long>> journalIds,
            Set<Long> previouslyReversed) {
        return new LoanDisbursalReversalContext(loanId, date, transactionIds, journalIds, previouslyReversed);
    }

    public static LoanDisbursalReversalContext current() {
        return CURRENT.get();
    }

    public boolean appliesTo(Long id) {
        return loanId.equals(id);
    }

    public boolean selects(Long transactionId) {
        return selectedTransactions.contains(transactionId);
    }

    public Set<Long> journalIds(Long transactionId) {
        return journalIds.getOrDefault(transactionId, Set.of());
    }

    public boolean wasPreviouslyReversed(Long transactionId) {
        return previouslyReversed.contains(transactionId);
    }

    public boolean handleOnce(Long transactionId) {
        return handled.add(transactionId);
    }

    public void attachRecovery(List<RecoveryAllocation> allocations, Long proofId, String hash) {
        this.recoveryAllocations = List.copyOf(allocations);
        this.recoveryProofId = proofId;
        this.undoHash = hash;
    }

    public List<RecoveryAllocation> recoveryAllocations() {
        return recoveryAllocations;
    }

    public Long recoveryProofId() {
        return recoveryProofId;
    }

    public String undoHash() {
        return undoHash;
    }

    public LocalDate date() {
        return date;
    }

    @Override
    public void close() {
        CURRENT.remove();
    }
}
