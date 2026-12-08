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

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.accounting.cutoff.AccountingCutoffPolicyService;
import org.apache.fineract.accounting.journalentry.domain.JournalEntry;
import org.apache.fineract.accounting.journalentry.domain.JournalEntryRepository;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.accounting.journalentry.service.LoanDisbursalReversalContext;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.account.domain.AccountTransferRepository;
import org.apache.fineract.portfolio.comite.service.LoanCommitteeFundingService;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRefinancingOperationRepository;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepository;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Reviews existing native postings and guards undo; does not assemble a new forward origination. */
@Service
@RequiredArgsConstructor
public class LoanDisbursalReversalService {

    private final LoanRepository loans;
    private final JournalEntryRepository journals;
    private final LoanCommitteeFundingService committee;
    private final AccountTransferRepository transfers;
    private final LoanRefinancingOperationRepository refinancing;
    private final PlatformSecurityContext security;
    private final AccountingCutoffPolicyService cutoff;
    private final AccountingProcessorHelper helper;
    private final EntityManager entityManager;
    private final LoanRecoveryReceiptService recoveryReceipts;

    private record Manifest(List<LoanTransaction> transactions, List<JournalEntry> entries, List<String> blockers, LocalDate earliest,
            String hash, LoanRecoveryReceiptService.RecoveryPlan recoveryPlan) {
    }

    public void assertNativeFundingAvailable(Loan loan) {
        loans.findAllByIdForRefinancingUpdate(List.of(loan.getId()));
        entityManager.refresh(loan, LockModeType.PESSIMISTIC_WRITE);
        committee.assertNativeFundingAvailable(loan.getId());
        recoveryReceipts.assertNoOutstandingReceipts(loan.getId());
    }

    public void captureCashDisbursal(Loan loan, LoanTransaction transaction, Long cashierId) {
        committee.captureCashDisbursal(loan, transaction, cashierId);
    }

    public Long fundingCashierId(Loan loan, java.math.BigDecimal requestedAmount) {
        return committee.fundingCashierId(loan, requestedAmount);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> preview(Long loanId, boolean lastTranche, String dateText) {
        Loan loan = access(loanId);
        LocalDate date;
        try {
            date = dateText == null || dateText.isBlank() ? DateUtils.getBusinessLocalDate() : LocalDate.parse(dateText);
        } catch (DateTimeParseException e) {
            throw rule("date.invalid", "Use an ISO reversal date");
        }
        Manifest m = manifest(loan, lastTranche, date);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("available", true);
        result.put("loanId", loanId);
        result.put("lastTranche", lastTranche);
        result.put("refinancing", loan.isTopup());
        result.put("transactionDate", date.toString());
        result.put("earliestReversalDate", m.earliest().toString());
        result.put("manifestHash", m.hash());
        result.put("canReverse", m.blockers().isEmpty());
        result.put("blockers", m.blockers());
        result.put("recoveryRequired", !loan.isTopup());
        result.put("financialReceiptAllocations",
                m.recoveryPlan().allocations().stream()
                        .map(a -> Map.of("receiptId", a.receiptId(), "nativeDisbursalTransactionId", a.nativeDisbursalTransactionId(),
                                "amount", a.amount(), "fundSourceAccountId", a.fundSourceAccountId(), "receiptReference",
                                a.receiptReference(), "instrument", a.instrument(), "date", a.date().toString()))
                        .toList());
        result.put("unrecordedRecoveryAmount", m.recoveryPlan().unrecordedAmount());
        result.put("recoveryReceiptWarning", m.recoveryPlan().allocations().isEmpty() ? null
                : "Recorded receipts are financially reconciled automatically, even when no optional proof is selected. Receipt balances above this undo capacity remain in recovery clearing for review.");
        result.put("replacementAccrualsExpected", lastTranche);
        result.put("replacementAccrualsPolicy", lastTranche
                ? "Native schedule reprocessing recalculates remaining-tranche accruals; original effective dates are retained and replacement GL is dated on the chosen reversal date."
                : "No future unposted schedule interest is reversed.");
        result.put("transactions", m.transactions().stream().map(t -> Map.of("id", t.getId(), "type", t.getTypeOf().getValue(), "date",
                t.getTransactionDate().toString(), "amount", t.getAmount())).toList());
        result.put("journals", m.entries().stream().map(j -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", j.getId());
            item.put("transactionId", j.getTransactionId());
            item.put("voucherId", j.getVoucher() == null ? null : j.getVoucher().getId());
            item.put("refNum", j.getReferenceNumber());
            item.put("accountId", j.getGlAccount().getId());
            item.put("accountCode", j.getGlAccount().getGlCode());
            item.put("accountName", j.getGlAccount().getName());
            item.put("officeId", j.getOffice().getId());
            item.put("currencyCode", j.getCurrencyCode());
            item.put("date", j.getTransactionDate().toString());
            item.put("debit", j.isDebitEntry());
            item.put("amount", j.getAmount());
            return item;
        }).toList());
        return result;
    }

    public LoanDisbursalReversalContext prepare(Loan loan, JsonCommand command, boolean lastTranche) {
        loans.findAllByIdForRefinancingUpdate(List.of(loan.getId()));
        entityManager.refresh(loan, LockModeType.PESSIMISTIC_WRITE);
        access(loan.getId());
        LocalDate date = command.localDateValueOfParameterNamed("transactionDate");
        if (date == null) {
            date = DateUtils.getBusinessLocalDate();
        }
        recoveryReceipts.lock(loan.getId());
        Manifest m = manifest(loan, lastTranche, date);
        if (!m.entries().isEmpty()) {
            List<JournalEntry> locked = journals
                    .findAllByIdForDisbursalReversalUpdate(m.entries().stream().map(JournalEntry::getId).toList());
            locked.forEach(entry -> entityManager.refresh(entry, LockModeType.PESSIMISTIC_WRITE));
            m = manifest(loan, lastTranche, date);
        }
        if (!m.blockers().isEmpty()) {
            throw rule("blocked", "Resolve disbursal reversal blockers: " + String.join(", ", m.blockers()));
        }
        String reason = command.stringValueOfParameterNamed("note");
        if (reason == null || reason.isBlank() || reason.length() > 1000) {
            throw rule("reason.required", "A reversal reason of up to 1000 characters is required");
        }
        if (!loan.isTopup()) {
            if (!m.hash().equals(command.stringValueOfParameterNamed("manifestHash"))) {
                throw rule("preview.changed", "Reload the reversal preview; the loan or accounting state changed");
            }
            String reference = command.stringValueOfParameterNamed("recoveryReference");
            if (!command.booleanPrimitiveValueOfParameterNamed("fundsRecovered") || reference == null || reference.isBlank()
                    || reference.length() > 250) {
                throw rule("recovery.required", "Confirm funds recovery and provide a receipt or bank return reference");
            }
        }
        Long proofId = command.longValueOfParameterNamed("recoveryProofId");
        if (loan.isTopup() && proofId != null)
            throw rule("refinancing.proof.owner.required", "Use the existing refinance cash-return owner");
        recoveryReceipts.validateProof(loan.getId(), proofId, date,
                m.transactions().stream().filter(LoanTransaction::isDisbursement).map(LoanTransaction::getId).collect(Collectors.toSet()));
        var reversalContext = LoanDisbursalReversalContext.open(loan.getId(), date,
                m.transactions().stream().map(LoanTransaction::getId).collect(Collectors.toSet()),
                m.entries().stream().filter(j -> j.getLoanTransactionId() != null)
                        .collect(Collectors.groupingBy(JournalEntry::getLoanTransactionId,
                                Collectors.mapping(JournalEntry::getId, Collectors.toSet()))),
                loan.getLoanTransactions().stream().filter(LoanTransaction::isReversed).map(LoanTransaction::getId)
                        .collect(Collectors.toSet()));
        reversalContext.attachRecovery(m.recoveryPlan().allocations(), proofId, m.hash());
        return reversalContext;
    }

    public void finish(Loan loan) {
        var context = LoanDisbursalReversalContext.current();
        if (context == null || !context.appliesTo(loan.getId())) {
            throw new IllegalStateException("No reviewed disbursal reversal context");
        }
        for (LoanTransaction transaction : loan.getLoanTransactions()) {
            if (transaction.isReversed() && context.selects(transaction.getId())) {
                transaction.reverse(transaction.getReversalExternalId(), context.date());
            }
        }
        recoveryReceipts.apply(loan, context);
    }

    private Manifest manifest(Loan loan, boolean lastTranche, LocalDate date) {
        List<String> blockers = new ArrayList<>();
        if (!loan.getStatus().isActive()) {
            blockers.add("native.active.status.required");
        }
        Set<Long> preserved = committee.preservedTransactionIds(loan.getId());
        if (loan.isComitePreProcessed() && !committee.hasTrackedPreparation(loan.getId())) {
            blockers.add("legacy.committee.manual.review.required");
        }
        List<LoanTransaction> disbursals = loan.getLoanTransactions().stream().filter(t -> !t.isReversed() && t.isDisbursement())
                .sorted(Comparator.comparing(LoanTransaction::getId)).toList();
        if (disbursals.isEmpty()) {
            blockers.add("native.disbursal.required");
        }
        if (lastTranche && (!loan.isMultiDisburmentLoan() || disbursals.size() < 2)) {
            blockers.add("multiple.disbursed.tranches.required");
        }
        LoanTransaction last = disbursals.isEmpty() ? null : disbursals.getLast();
        List<LoanTransaction> selected = loan.getLoanTransactions().stream().filter(t -> !t.isReversed() && t.getId() != null)
                .filter(t -> !preserved.contains(t.getId()))
                .filter(t -> !lastTranche
                        || last != null && t.getId() >= last.getId() && !t.getTransactionDate().isBefore(last.getTransactionDate()))
                .sorted(Comparator.comparing(LoanTransaction::getId)).toList();
        Set<Long> refinanceOwned = loan.isTopup()
                ? refinancing.findFirstByLoanIdOrderByIdDesc(loan.getId()).map(op -> Set.copyOf(op.getTransactionIds())).orElse(Set.of())
                : Set.of();
        for (LoanTransaction t : selected) {
            int type = t.getTypeOf().getValue();
            if (!refinanceOwned.contains(t.getId()) && !Set.of(1, 5, 10, 19, 28, 32, 34, 46).contains(type)) {
                blockers.add("later.activity.transaction." + t.getId());
            }
        }
        if (!loan.isTopup() && !transfers.findAllByLoanId(loan.getId()).isEmpty()) {
            blockers.add("linked.transfer.requires.owner.review");
        }
        List<JournalEntry> entries = new ArrayList<>();
        for (LoanTransaction t : selected) {
            entries.addAll(journals.findByLoanTransactionIdAndReversedFalseOrderByIdAsc(t.getId()));
        }
        if (loan.isTopup()) {
            var operation = refinancing.findFirstByLoanIdOrderByIdDesc(loan.getId());
            if (operation.isEmpty() || operation.get().isReversed()) {
                blockers.add("refinancing.operation.requires.review");
            } else {
                if (operation.get().outstandingCash().signum() > 0) {
                    blockers.add("cash.return.required");
                }
                entries.addAll(journals.findAllById(operation.get().getJournalEntryIds()));
            }
        }
        entries = entries.stream().distinct().sorted(Comparator.comparing(JournalEntry::getId)).toList();
        if (!disbursals.isEmpty() && entries.isEmpty() && !disbursals.stream().allMatch(committee::ownsCashDisbursalAccounting)
                && (loan.isCashBasedAccountingEnabledOnLoanProduct() || loan.isUpfrontAccrualAccountingEnabledOnLoanProduct()
                        || loan.isPeriodicAccrualAccountingEnabledOnLoanProduct())) {
            blockers.add("original.accounting.provenance.required");
        }
        Map<String, BigDecimal> balances = new LinkedHashMap<>();
        for (JournalEntry entry : entries) {
            String key = entry.getOffice().getId() + ":" + entry.getCurrencyCode();
            balances.merge(key, entry.isDebitEntry() ? entry.getAmount() : entry.getAmount().negate(), BigDecimal::add);
        }
        if (balances.values().stream().anyMatch(amount -> amount.signum() != 0)) {
            blockers.add("original.accounting.manifest.unbalanced");
        }
        LocalDate earliest = selected.stream().map(LoanTransaction::getTransactionDate).max(LocalDate::compareTo)
                .orElse(loan.getApprovedOnDate() == null ? DateUtils.getBusinessLocalDate() : loan.getApprovedOnDate());
        earliest = entries.stream().map(JournalEntry::getTransactionDate).max(LocalDate::compareTo)
                .filter(d -> d.isAfter(earliestDate(selected, loan))).orElse(earliest);
        if (date.isBefore(earliest) || date.isAfter(DateUtils.getBusinessLocalDate())) {
            blockers.add("reversal.date.outside.allowed.range");
        }
        try {
            cutoff.assertJournalPersistenceAllowed(date);
            for (Long office : entries.stream().map(j -> j.getOffice().getId()).collect(Collectors.toSet())) {
                helper.checkForBranchClosures(helper.getLatestClosureByBranch(office), date);
            }
        } catch (AbstractPlatformDomainRuleException e) {
            blockers.add("accounting.date.closed.or.before.native.boundary");
        }
        if (entries.stream().anyMatch(j -> j.getVoucher() != null && "ARISSTO_HISTORICAL_GL_IMPORT".equals(j.getVoucher().getOrigin()))) {
            blockers.add("imported.journals.require.owner.review");
        }
        var recoveryPlan = loan.isTopup() ? LoanRecoveryReceiptService.RecoveryPlan.empty()
                : recoveryReceipts.plan(loan, selected, entries, date);
        blockers.addAll(recoveryPlan.blockers());
        String state = loan.getId() + "|" + loan.getStatus() + "|" + lastTranche + "|" + date + "|" + preserved.stream().sorted().toList()
                + "|"
                + selected.stream()
                        .map(t -> t.getId() + ":" + t.getTypeOf().getValue() + ":" + t.getAmount() + ":" + t.getTransactionDate())
                        .collect(Collectors.joining(";"))
                + "|"
                + entries.stream()
                        .map(j -> j.getId() + ":" + j.getGlAccount().getId() + ":" + j.getOffice().getId() + ":" + j.getCurrencyCode() + ":"
                                + j.getTransactionDate() + ":" + j.getType() + ":" + j.getAmount() + ":" + j.isReversed())
                        .collect(Collectors.joining(";"));
        state = state + "|RECOVERY:" + recoveryPlan.fingerprint();
        return new Manifest(selected, entries, blockers.stream().distinct().toList(), earliest, digest(state), recoveryPlan);
    }

    private LocalDate earliestDate(List<LoanTransaction> selected, Loan loan) {
        return selected.stream().map(LoanTransaction::getTransactionDate).max(LocalDate::compareTo)
                .orElse(loan.getApprovedOnDate() == null ? DateUtils.getBusinessLocalDate() : loan.getApprovedOnDate());
    }

    private Loan access(Long loanId) {
        Loan loan = loans.findById(loanId).orElseThrow();
        if (!loan.getOffice().getHierarchy().startsWith(security.authenticatedUser().getOffice().getHierarchy())) {
            throw rule("office.access.denied", "Loan is outside the operator's office scope");
        }
        return loan;
    }

    private String digest(String state) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(state.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private GeneralPlatformDomainRuleException rule(String code, String message) {
        return new GeneralPlatformDomainRuleException("error.msg.loan.disbursal.reversal." + code, message);
    }
}
