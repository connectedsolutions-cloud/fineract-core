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
package org.apache.fineract.portfolio.comite.service;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.accounting.common.AccountingConstants.FinancialActivity;
import org.apache.fineract.accounting.cutoff.AccountingCutoffPolicyService;
import org.apache.fineract.accounting.financialactivityaccount.domain.FinancialActivityAccountRepositoryWrapper;
import org.apache.fineract.accounting.journalentry.domain.GlVoucher;
import org.apache.fineract.accounting.journalentry.domain.JournalEntry;
import org.apache.fineract.accounting.journalentry.domain.JournalEntryRepository;
import org.apache.fineract.accounting.journalentry.domain.JournalEntryType;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.accounting.journalentry.service.GlVoucherWriteService;
import org.apache.fineract.accounting.journalentry.service.JournalEntryPersistenceService;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResultBuilder;
import org.apache.fineract.infrastructure.core.domain.ExternalId;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.PortfolioProductType;
import org.apache.fineract.portfolio.comite.domain.LoanCommitteeFundingEntry;
import org.apache.fineract.portfolio.comite.domain.LoanCommitteeFundingOperation;
import org.apache.fineract.portfolio.comite.domain.LoanCommitteeFundingRepository;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepository;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRepository;
import org.apache.fineract.portfolio.treasury.domain.TreasuryBankAccountRepository;
import org.apache.fineract.portfolio.treasury.service.TreasuryMovementCommand;
import org.apache.fineract.portfolio.treasury.service.TreasuryMovementService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Additive provenance for existing comité accounting; never reconstructs ownership for legacy preparations. */
@Service
@RequiredArgsConstructor
public class LoanCommitteeFundingService {

    private final EntityManager entityManager;
    private final LoanCommitteeCashCustodyService cashCustody;
    private final LoanCommitteeFundingRepository operations;
    private final LoanRepository loans;
    private final LoanTransactionRepository transactions;
    private final JournalEntryRepository journals;
    private final AccountingProcessorHelper helper;
    private final JournalEntryPersistenceService persistence;
    private final GlVoucherWriteService vouchers;
    private final PlatformSecurityContext security;
    private final AccountingCutoffPolicyService cutoff;
    private final TreasuryMovementService treasury;
    private final TreasuryBankAccountRepository banks;
    private final FinancialActivityAccountRepositoryWrapper mappings;

    /** Returned allocations cannot be reused by a later native payout. Historical/direct loans remain unchanged. */
    public void assertNativeFundingAvailable(Long loanId) {
        operations.findFirstByLoanIdOrderByIdDesc(loanId).ifPresent(op -> {
            if (op.isReversed()) {
                throw rule("funding.returned", "Committee funds were returned; prepare and fund a new allocation before disbursement");
            }
            if (!"READY_AT_CASHIER".equals(op.getReadiness())) {
                throw rule("funding.not.ready", "Complete the current committee cashier funding before native disbursement");
            }
            cashCustody.requirePayoutAvailable(op);
        });
    }

    public Long fundingCashierId(Loan loan, BigDecimal requestedAmount) {
        return operations.findFirstByLoanIdOrderByIdDesc(loan.getId()).filter(o -> !o.isReversed()).map(op -> {
            if (loan.isMultiDisburmentLoan() || loan.getNetDisbursalAmount() == null
                    || loan.getNetDisbursalAmount().compareTo(op.getAmount()) != 0
                    || requestedAmount != null && requestedAmount.compareTo(loan.getPrincipal().getAmount()) != 0) {
                throw rule("payout.scope.changed",
                        "Committee custody requires the original full single-disbursement allocation; review changed or tranche payouts");
            }
            return cashCustody.requirePayoutAvailable(op);
        }).orElse(null);
    }

    /** Only a proved, fully funded cash allocation owns native payout accounting. Bank transfers never enter here. */
    public void captureCashDisbursal(Loan loan, LoanTransaction transaction, Long cashierId) {
        var op = operations.findFirstByLoanIdOrderByIdDesc(loan.getId())
                .orElseThrow(() -> rule("funding.trace.missing", "Cash payout requires a tracked funding allocation"));
        entityManager.refresh(op, LockModeType.PESSIMISTIC_WRITE);
        var detail = transaction.getPaymentDetail();
        if (op.isReversed() || !"READY_AT_CASHIER".equals(op.getReadiness()) || cashierId == null || !transaction.isDisbursement()
                || transaction.getId() == null || detail == null || detail.getPaymentType() == null
                || !Boolean.TRUE.equals(detail.getPaymentType().getIsCashPayment()) || !cashierId.equals(transaction.getCashierId())
                || !cashierId.equals(op.getCashierId()) || !cashierId.equals(fundingCashierId(loan, transaction.getAmount()))
                || op.getFundingMovementId() == null || op.getReadyDate() == null
                || transaction.getTransactionDate().isBefore(op.getReadyDate())
                || !op.getEntries().stream().anyMatch(e -> "PREPARATION".equals(e.getStage()))
                || !op.getEntries().stream().anyMatch(e -> "CUSTODY".equals(e.getStage()))
                || !op.getEntries().stream().anyMatch(e -> "CLEARING".equals(e.getStage()))) {
            throw rule("payout.provenance.invalid", "Native cash payout does not match its completed committee funding trace");
        }
        op.getCashDisbursalTransactionIds().add(transaction.getId());
        operations.saveAndFlush(op);
    }

    public boolean ownsCashDisbursalAccounting(LoanTransaction transaction) {
        return transaction.isDisbursement() && transaction.getId() != null && operations.ownsCashDisbursal(transaction.getId());
    }

    public boolean hasTrackedPreparation(Long loanId) {
        return operations.findFirstByLoanIdOrderByIdDesc(loanId).filter(o -> !o.isReversed()).isPresent();
    }

    public Set<Long> preservedTransactionIds(Long loanId) {
        return operations.findFirstByLoanIdOrderByIdDesc(loanId).filter(o -> !o.isReversed()).map(o -> Set.copyOf(o.getTransactionIds()))
                .orElse(Set.of());
    }

    /** Called only in the transaction which created these exact preparation transactions. No financial mutation. */
    public void capturePreparation(Long sessionId, Loan loan, LocalDate date, Set<Long> ids, String scheduleBefore) {
        if (hasTrackedPreparation(loan.getId())) {
            throw rule("already.prepared", "A tracked comité allocation already exists");
        }
        LoanCommitteeFundingOperation op = new LoanCommitteeFundingOperation();
        op.setLoanId(loan.getId());
        op.setOfficeId(loan.getOfficeId());
        op.setSessionId(sessionId);
        op.setOperationDate(date);
        op.setAmount(loan.getNetDisbursalAmount());
        op.setCurrencyCode(loan.getCurrencyCode());
        op.setScheduleBefore(scheduleBefore);
        op.setScheduleAfter(scheduleSnapshot(loan));
        op.setCreatedBy(security.authenticatedUser().getId());
        op.getTransactionIds().addAll(ids);
        for (Long id : ids) {
            for (JournalEntry j : journals.findByLoanTransactionIdAndReversedFalseOrderByIdAsc(id)) {
                op.getEntries().add(new LoanCommitteeFundingEntry(j.getId(), "PREPARATION", j.getAmount(), true));
            }
        }
        operations.saveAndFlush(op);
    }

    /** Link the shared funding owner; reversing one allocation never reverses this shared withdrawal. */
    public void captureFunding(Long sessionId, List<Loan> funded, org.apache.fineract.portfolio.treasury.domain.TreasuryMovement movement) {
        for (Loan loan : funded) {
            operations.findFirstByLoanIdOrderByIdDesc(loan.getId()).filter(o -> !o.isReversed() && sessionId.equals(o.getSessionId()))
                    .ifPresent(o -> {
                        o.setFundingMovementId(movement.getId());
                        o.setFundingTransactionId(movement.getJournalTransactionId());
                        o.setFundingRefNum(movement.getRefNum());
                        o.setFundingDate(movement.getBusinessDate());
                        operations.saveAndFlush(o);
                    });
        }
    }

    /** Capture the selected loan share at the same time as tx2/tx3. Existing postings are unchanged. */
    @Transactional
    public void captureReady(Long sessionId, List<Loan> funded, LocalDate date) {
        List<JournalEntry> custody = journals.findJournalEntries("COMTE-S" + sessionId + "-cashierCashReception",
                PortfolioProductType.LOAN.getValue());
        List<JournalEntry> clearing = journals.findJournalEntries("COMTE-S" + sessionId + "-disbursementPayableClearing",
                PortfolioProductType.LOAN.getValue());
        if (custody.size() != 2 || clearing.isEmpty()) {
            throw rule("funding.trace.missing", "Cashier custody and clearing journals are required");
        }
        for (Loan loan : funded.stream().sorted(Comparator.comparing(Loan::getId)).toList()) {
            var existing = operations.findFirstByLoanIdOrderByIdDesc(loan.getId());
            // Older preparations stay manual-first: never infer prep ownership from an amount/date or loan entityId.
            if (existing.isEmpty() || existing.get().isReversed() || !sessionId.equals(existing.get().getSessionId())) {
                continue;
            }
            LoanCommitteeFundingOperation op = existing.get();
            entityManager.refresh(op, LockModeType.PESSIMISTIC_WRITE);
            if (!"PREPARED".equals(op.getReadiness())) {
                throw rule("already.funded", "A funded allocation cannot be captured twice");
            }
            List<JournalEntry> own = clearing.stream().filter(j -> j.isDebitEntry() && loan.getId().equals(j.getEntityId())).toList();
            List<JournalEntry> cash = clearing.stream().filter(JournalEntry::isCreditEntry).toList();
            if (own.size() != 1 || cash.size() != 1 || own.get(0).getAmount().compareTo(op.getAmount()) != 0
                    || !validFundingTrace(op, loan, custody, clearing)) {
                throw rule("funding.trace.invalid", "The selected loan allocation does not match its custody and clearing journals");
            }
            for (JournalEntry j : custody) {
                op.getEntries().add(new LoanCommitteeFundingEntry(j.getId(), "CUSTODY", op.getAmount(), false));
            }
            op.getEntries().add(new LoanCommitteeFundingEntry(own.get(0).getId(), "CLEARING", op.getAmount(), true));
            op.getEntries().add(new LoanCommitteeFundingEntry(cash.get(0).getId(), "CLEARING", op.getAmount(), false));
            cashCustody.receive(op, date);
            op.setReadyDate(date);
            op.setReadiness("READY_AT_CASHIER");
            operations.saveAndFlush(op);
        }
    }

    @Transactional(readOnly = true)
    public Map<String, Object> read(Long loanId) {
        Loan loan = access(loanId);
        var found = operations.findFirstByLoanIdOrderByIdDesc(loanId);
        if (found.isEmpty()) {
            return Map.of("loanId", loanId, "available", false, "manualReviewRequired", loan.isComitePreProcessed(), "canReverse", false,
                    "blockers", loan.isComitePreProcessed() ? List.of("legacy.preparation.manual.review.required") : List.of());
        }
        LoanCommitteeFundingOperation op = found.get();
        List<String> blockers = blockers(op, loan);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("loanId", loanId);
        result.put("available", true);
        result.put("manualReviewRequired", false);
        result.put("operationId", op.getId());
        result.put("sessionId", op.getSessionId());
        result.put("readiness", op.getReadiness());
        result.put("operationDate", op.getOperationDate().toString());
        result.put("readyDate", op.getReadyDate() == null ? null : op.getReadyDate().toString());
        result.put("cashierId", op.getCashierId());
        result.put("cashierReceiptId", op.getCashierReceiptId());
        result.put("cashDisbursalTransactionIds", op.getCashDisbursalTransactionIds().stream().sorted().toList());
        result.put("cashierReturnId", op.getCashierReturnId());
        result.put("fundingMovementId", op.getFundingMovementId());
        result.put("fundingTransactionId", op.getFundingTransactionId());
        result.put("fundingRefNum", op.getFundingRefNum());
        result.put("fundingDate", op.getFundingDate() == null ? null : op.getFundingDate().toString());
        result.put("amount", op.getAmount());
        result.put("currencyCode", op.getCurrencyCode());
        result.put("canReverse", blockers.isEmpty());
        result.put("blockers", blockers);
        result.put("reversalDate", op.getReversalDate() == null ? null : op.getReversalDate().toString());
        result.put("destination", op.getDestination());
        result.put("receiptReference", op.getReceiptReference());
        result.put("bankReference", op.getBankReference());
        result.put("bankMovementId", op.getBankMovementId());
        result.put("voucherId", op.getVoucherId());
        result.put("reversalTransactionId", op.isReversed() ? "COMTE-R" + op.getId() : null);
        result.put("history", operations.findByLoanIdOrderByIdAsc(loanId).stream().map(o -> {
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("operationId", o.getId());
            h.put("sessionId", o.getSessionId());
            h.put("readiness", o.getReadiness());
            h.put("reversalDate", o.getReversalDate() == null ? null : o.getReversalDate().toString());
            h.put("voucherId", o.getVoucherId());
            h.put("note", o.getNote());
            h.put("destination", o.getDestination());
            h.put("receiptReference", o.getReceiptReference());
            h.put("bankMovementId", o.getBankMovementId());
            return h;
        }).toList());
        result.put("entries", op.getEntries().stream().sorted(Comparator.comparing(LoanCommitteeFundingEntry::getJournalEntryId)).map(e -> {
            JournalEntry j = journals.findById(e.getJournalEntryId()).orElseThrow();
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("journalEntryId", j.getId());
            line.put("stage", e.getStage());
            line.put("accountId", j.getGlAccount().getId());
            line.put("accountCode", j.getGlAccount().getGlCode());
            line.put("officeId", j.getOffice().getId());
            line.put("type", j.isDebitEntry() ? "DEBIT" : "CREDIT");
            line.put("currencyCode", j.getCurrencyCode());
            line.put("amount", e.getAmount());
            line.put("transactionDate", j.getTransactionDate().toString());
            line.put("transactionId", j.getTransactionId());
            line.put("voucherId", j.getVoucher() == null ? null : j.getVoucher().getId());
            line.put("refNum", j.getReferenceNumber());
            line.put("reversalJournalEntryId", e.getReversalJournalEntryId());
            return line;
        }).toList());
        return result;
    }

    private List<String> blockers(LoanCommitteeFundingOperation op, Loan loan) {
        List<String> result = new ArrayList<>();
        if (!loan.getOfficeId().equals(op.getOfficeId())) {
            result.add("office.changed.requires.review");
        }
        if (op.isReversed()) {
            result.add("already.reversed");
        }
        if (op.getFundingMovementId() == null) {
            result.add("funding.owner.missing");
        }
        if (!"READY_AT_CASHIER".equals(op.getReadiness())) {
            result.add("cashier.funding.not.ready");
        }
        if ("READY_AT_CASHIER".equals(op.getReadiness()) && !cashCustody.hasReceipt(op)) {
            result.add("cashier.custody.receipt.missing");
        }
        if (!loan.isApproved() || !loan.isNotDisbursed()) {
            result.add("native.undo.required");
        }
        if (!loan.isComitePreProcessed()) {
            result.add("preparation.state.mismatch");
        }
        if (loan.getLoanTransactions().stream()
                .anyMatch(t -> !t.isReversed() && t.getInterestPortion() != null && t.getInterestPortion().signum() > 0)) {
            result.add("accrued.interest.present");
        }
        if (loan.getLoanTransactions().stream().anyMatch(t -> !t.isReversed() && !op.getTransactionIds().contains(t.getId())
                && t.getAmount() != null && t.getAmount().signum() > 0)) {
            result.add("later.transaction.requires.review");
        }
        if (op.getAmount() == null || op.getAmount().signum() <= 0) {
            result.add("allocation.amount.invalid");
        }
        if (op.getEntries().stream().noneMatch(e -> "PREPARATION".equals(e.getStage()))) {
            result.add("preparation.accounting.missing");
        }
        for (Long id : op.getTransactionIds()) {
            if (transactions.findById(id).filter(t -> !t.isReversed()).isEmpty()) {
                result.add("original.transaction.changed");
                break;
            }
        }
        for (LoanCommitteeFundingEntry e : op.getEntries()) {
            var j = journals.findById(e.getJournalEntryId());
            if (j.isEmpty() || j.get().isReversed() || j.get().getAmount().compareTo(e.getAmount()) < 0
                    || (e.isWholeLine() && j.get().getAmount().compareTo(e.getAmount()) != 0)) {
                result.add("original.journal.changed");
                break;
            }
        }
        if ("READY_AT_CASHIER".equals(op.getReadiness())) {
            for (String stage : List.of("PREPARATION", "CLEARING", "CUSTODY")) {
                try {
                    validateBalance(op, stage);
                } catch (GeneralPlatformDomainRuleException ex) {
                    result.add("allocation.trace.invalid");
                    break;
                }
            }
        }
        if (!scheduleMatches(op, loan)) {
            result.add("schedule.state.changed");
        }
        return result;
    }

    @Transactional
    public CommandProcessingResult reverse(Long loanId, JsonCommand command) {
        security.authenticatedUser().validateHasPermissionTo("REVERSECOMMITTEEFUNDING_LOAN");
        Loan loan = loans.findAllByIdForRefinancingUpdate(List.of(loanId)).stream().findFirst().orElseThrow();
        entityManager.refresh(loan, LockModeType.PESSIMISTIC_WRITE);
        access(loanId);
        String key = required(command, "externalId", 100);
        var retry = operations.findByExternalId(key);
        if (retry.isPresent()) {
            LoanCommitteeFundingOperation previous = retry.get();
            if (!loanId.equals(previous.getLoanId()) || !previous.isReversed()
                    || !Objects.equals(previous.getDestination(), command.stringValueOfParameterNamed("destination"))
                    || !Objects.equals(previous.getReceiptReference(), command.stringValueOfParameterNamed("receiptReference"))
                    || !Objects.equals(previous.getNote(), command.stringValueOfParameterNamed("note"))
                    || (command.localDateValueOfParameterNamed("transactionDate") != null
                            && !Objects.equals(previous.getReversalDate(), command.localDateValueOfParameterNamed("transactionDate")))
                    || !Objects.equals(previous.getDestinationBankId(), command.longValueOfParameterNamed("bankAccountId"))
                    || !Objects.equals(previous.getBankReference(), command.stringValueOfParameterNamed("bankReference"))
                    || !Boolean.TRUE.equals(command.booleanObjectValueOfParameterNamed("custodyConfirmed"))) {
                throw rule("retry.conflict", "The retry reference belongs to another reversal request");
            }
            return result(loan, previous);
        }
        LoanCommitteeFundingOperation op = operations.findFirstByLoanIdOrderByIdDesc(loanId)
                .orElseThrow(() -> rule("legacy.manual.review", "Existing preparations require controlled manual correction"));
        entityManager.refresh(op, LockModeType.PESSIMISTIC_WRITE);
        List<Long> originalIds = op.getEntries().stream().map(LoanCommitteeFundingEntry::getJournalEntryId).distinct().sorted().toList();
        List<JournalEntry> locked = journals.findAllByIdForDisbursalReversalUpdate(originalIds);
        if (locked.size() != originalIds.size()) {
            throw rule("journal.missing", "An original allocation journal is missing");
        }
        locked.forEach(j -> entityManager.refresh(j, LockModeType.PESSIMISTIC_WRITE));
        List<String> blockers = blockers(op, loan);
        if (!blockers.isEmpty()) {
            throw rule("blocked", String.join(", ", blockers));
        }
        String note = required(command, "note", 1000);
        String receipt = required(command, "receiptReference", 100);
        String destination = required(command, "destination", 10);
        if (!Set.of("VAULT", "BANK").contains(destination)
                || !Boolean.TRUE.equals(command.booleanObjectValueOfParameterNamed("custodyConfirmed"))) {
            throw rule("custody.required", "An acknowledged return to vault or bank is required");
        }
        LocalDate date = command.localDateValueOfParameterNamed("transactionDate");
        if (date == null) {
            date = DateUtils.getBusinessLocalDate();
        }
        if (loan.getApprovedOnDate() != null && date.isBefore(loan.getApprovedOnDate())) {
            throw rule("date.before.approval", "Return date cannot precede approval");
        }
        validateDate(op, date);
        // All stages must balance independently before any contra is posted.
        validateBalance(op, "PREPARATION");
        validateBalance(op, "CLEARING");
        validateBalance(op, "CUSTODY");
        Long bankId = null;
        String bankReference = null;
        if ("BANK".equals(destination)) {
            bankId = command.longValueOfParameterNamed("bankAccountId");
            bankReference = required(command, "bankReference", 100);
            if (bankId == null) {
                throw rule("bank.required", "Select the receiving bank account");
            }
            var bank = banks.findById(bankId).orElseThrow(() -> rule("bank.missing", "Bank account not found"));
            if (!bank.isActive() || !op.getCurrencyCode().equals(bank.getCurrencyCode())
                    || (bank.getOffice() != null && !loan.getOfficeId().equals(bank.getOffice().getId()))) {
                throw rule("bank.invalid", "Receiving bank must be active and match office/currency");
            }
            var vault = mappings.findByFinancialActivityTypeWithNotFoundDetection(FinancialActivity.CASH_AT_MAINVAULT.getValue())
                    .getGlAccount();
            // Treasury owns the vault-to-bank posting. A changed vault mapping needs a reviewed route, not a hidden
            // mismatch.
            boolean matches = op.getEntries().stream().filter(e -> "CUSTODY".equals(e.getStage()))
                    .map(e -> journals.findById(e.getJournalEntryId()).orElseThrow())
                    .anyMatch(j -> j.isCreditEntry() && j.getGlAccount().getId().equals(vault.getId()));
            if (!matches) {
                throw rule("vault.mapping.changed", "Review the vault mapping before returning funds to bank");
            }
        }
        cashCustody.returnFunds(op);
        GlVoucher voucher = vouchers.createNative("COMITE_FUNDING_REVERSAL", "Reversión de fondos de otorgamiento",
                "COMITE_FUNDING_OPERATION", op.getId().toString());
        String transactionId = "COMTE-R" + op.getId();
        for (String stage : List.of("CLEARING", "PREPARATION", "CUSTODY")) {
            for (LoanCommitteeFundingEntry e : op.getEntries().stream().filter(e -> stage.equals(e.getStage())).toList()) {
                JournalEntry original = journals.findById(e.getJournalEntryId()).orElseThrow();
                JournalEntry contra = JournalEntry.createNew(original.getOffice(), original.getPaymentDetail(), original.getGlAccount(),
                        original.getCurrencyCode(), transactionId, false, date,
                        original.isDebitEntry() ? JournalEntryType.CREDIT : JournalEntryType.DEBIT, e.getAmount(), note,
                        PortfolioProductType.LOAN.getValue(), loanId, null, original.getLoanTransactionId(), null, null, null,
                        original.getDimensions());
                contra.setVoucher(voucher);
                contra.setJournalNumberGroupKey(transactionId);
                persistence.saveAndFlush(contra);
                e.setReversalJournalEntryId(contra.getId());
                if (e.isWholeLine()) {
                    original.setReversed(true);
                    original.setReversalJournalEntry(contra);
                    journals.save(original);
                }
            }
        }
        for (Long id : op.getTransactionIds()) {
            LoanTransaction t = transactions.findById(id).orElseThrow();
            t.reverse(ExternalId.empty(), date);
            transactions.save(t);
        }
        if ("BANK".equals(destination)) {
            var movement = treasury.post(new TreasuryMovementCommand(TreasuryMovementService.TYPE_VAULT_TO_BANK, date, date,
                    loan.getOfficeId(), op.getAmount(), null, bankId, null, null, bankReference, null, null,
                    "Comité funding return " + op.getId() + "; receipt " + receipt));
            op.setBankMovementId(movement.getId());
        }
        restoreSchedule(op, loan);
        loan.setComitePreProcessed(false);
        loans.saveAndFlush(loan);
        op.setReversed(true);
        op.setReadiness("REVERSED");
        op.setReversalDate(date);
        op.setExternalId(key);
        op.setDestination(destination);
        op.setReceiptReference(receipt);
        op.setBankReference(bankReference);
        op.setDestinationBankId(bankId);
        op.setNote(note);
        op.setVoucherId(voucher.getId());
        op.setReversedBy(security.authenticatedUser().getId());
        operations.saveAndFlush(op);
        return result(loan, op);
    }

    public record AccrualSnapshot(int installmentNumber, BigDecimal interest, BigDecimal fee, BigDecimal penalty) {
    }

    public String scheduleSnapshot(Loan loan) {
        return new com.google.gson.Gson()
                .toJson(loan.getRepaymentScheduleInstallments().stream()
                        .map(i -> new AccrualSnapshot(i.getInstallmentNumber(), i.getInterestAccrued(loan.getCurrency()).getAmount(),
                                i.getFeeAccrued(loan.getCurrency()).getAmount(), i.getPenaltyAccrued(loan.getCurrency()).getAmount()))
                        .toList());
    }

    private boolean scheduleMatches(LoanCommitteeFundingOperation op, Loan loan) {
        if (op.getScheduleBefore() == null || op.getScheduleAfter() == null) {
            return false;
        }
        var gson = new com.google.gson.Gson();
        AccrualSnapshot[] before = gson.fromJson(op.getScheduleBefore(), AccrualSnapshot[].class);
        AccrualSnapshot[] after = gson.fromJson(op.getScheduleAfter(), AccrualSnapshot[].class);
        AccrualSnapshot[] current = gson.fromJson(scheduleSnapshot(loan), AccrualSnapshot[].class);
        if (before.length != after.length || before.length != current.length) {
            return false;
        }
        for (int i = 0; i < before.length; i++) {
            // Native undo can already have restored the pre-preparation zero components.
            if (!sameSnapshot(current[i], before[i]) && !sameSnapshot(current[i], after[i])) {
                return false;
            }
        }
        return true;
    }

    private boolean sameSnapshot(AccrualSnapshot a, AccrualSnapshot b) {
        return a.installmentNumber() == b.installmentNumber() && a.interest().compareTo(b.interest()) == 0
                && a.fee().compareTo(b.fee()) == 0 && a.penalty().compareTo(b.penalty()) == 0;
    }

    private void restoreSchedule(LoanCommitteeFundingOperation op, Loan loan) {
        if (!scheduleMatches(op, loan)) {
            throw rule("schedule.changed", "Review changed installment accrual components before removing funding");
        }
        AccrualSnapshot[] before = new com.google.gson.Gson().fromJson(op.getScheduleBefore(), AccrualSnapshot[].class);
        for (AccrualSnapshot snapshot : before) {
            var installment = loan.getRepaymentScheduleInstallments().stream()
                    .filter(i -> i.getInstallmentNumber().equals(snapshot.installmentNumber())).findFirst().orElseThrow();
            installment.setInterestAccrued(snapshot.interest());
            installment.setFeeAccrued(snapshot.fee());
            installment.setPenaltyAccrued(snapshot.penalty());
        }
    }

    private boolean validFundingTrace(LoanCommitteeFundingOperation op, Loan loan, List<JournalEntry> custody,
            List<JournalEntry> clearing) {
        if (custody.stream().filter(JournalEntry::isDebitEntry).count() != 1
                || custody.stream().filter(JournalEntry::isCreditEntry).count() != 1) {
            return false;
        }
        for (JournalEntry j : custody) {
            if (!op.getCurrencyCode().equals(j.getCurrencyCode()) || !loan.getOfficeId().equals(j.getOffice().getId())
                    || j.getAmount().compareTo(op.getAmount()) < 0) {
                return false;
            }
        }
        BigDecimal debit = clearing.stream().filter(JournalEntry::isDebitEntry).map(JournalEntry::getAmount).reduce(BigDecimal.ZERO,
                BigDecimal::add);
        BigDecimal credit = clearing.stream().filter(JournalEntry::isCreditEntry).map(JournalEntry::getAmount).reduce(BigDecimal.ZERO,
                BigDecimal::add);
        if (debit.compareTo(credit) != 0 || custody.get(0).getAmount().compareTo(custody.get(1).getAmount()) != 0
                || credit.compareTo(custody.get(0).getAmount()) != 0) {
            return false;
        }
        JournalEntry teller = custody.stream().filter(JournalEntry::isDebitEntry).findFirst().orElseThrow();
        return clearing.stream()
                .allMatch(j -> op.getCurrencyCode().equals(j.getCurrencyCode()) && loan.getOfficeId().equals(j.getOffice().getId()))
                && clearing.stream().filter(JournalEntry::isCreditEntry)
                        .allMatch(j -> j.getGlAccount().getId().equals(teller.getGlAccount().getId()));
    }

    private void validateDate(LoanCommitteeFundingOperation op, LocalDate date) {
        if (date.isAfter(DateUtils.getBusinessLocalDate()) || date.isBefore(op.getOperationDate()) || date.isBefore(op.getReadyDate())) {
            throw rule("date.invalid", "Return date must follow preparation/funding and cannot be in the future");
        }
        cutoff.assertJournalPersistenceAllowed(date);
        for (LoanCommitteeFundingEntry e : op.getEntries()) {
            JournalEntry j = journals.findById(e.getJournalEntryId()).orElseThrow();
            if (date.isBefore(j.getTransactionDate())) {
                throw rule("date.before.original", "Return date cannot precede any affected posting");
            }
            helper.checkForBranchClosures(helper.getLatestClosureByBranch(j.getOffice().getId()), date);
        }
    }

    private void validateBalance(LoanCommitteeFundingOperation op, String stage) {
        BigDecimal balance = BigDecimal.ZERO;
        for (LoanCommitteeFundingEntry e : op.getEntries()) {
            if (stage.equals(e.getStage())) {
                JournalEntry j = journals.findById(e.getJournalEntryId()).orElseThrow();
                balance = balance.add(j.isDebitEntry() ? e.getAmount() : e.getAmount().negate());
                if (!op.getCurrencyCode().equals(j.getCurrencyCode())) {
                    throw rule("currency.invalid", "Allocation currency mismatch");
                }
            }
        }
        if (balance.signum() != 0) {
            throw rule("unbalanced.original", "The original stage is not balanced; controlled manual review is required");
        }
    }

    private Loan access(Long loanId) {
        Loan loan = loans.findById(loanId).orElseThrow();
        if (!loan.getOffice().getHierarchy().startsWith(security.authenticatedUser().getOffice().getHierarchy())) {
            throw rule("office.denied", "Loan outside operator office scope");
        }
        return loan;
    }

    private String required(JsonCommand command, String field, int max) {
        String value = command.stringValueOfParameterNamed(field);
        if (value == null || value.isBlank() || value.length() > max) {
            throw rule("field.required", "Required bounded field: " + field);
        }
        return value;
    }

    private CommandProcessingResult result(Loan loan, LoanCommitteeFundingOperation op) {
        return new CommandProcessingResultBuilder().withLoanId(loan.getId()).withEntityId(op.getId()).withOfficeId(loan.getOfficeId())
                .with(Map.of("operationId", op.getId(), "readiness", op.getReadiness(), "voucherId", op.getVoucherId())).build();
    }

    private static GeneralPlatformDomainRuleException rule(String suffix, String message) {
        return new GeneralPlatformDomainRuleException("error.msg.loan.committee.funding." + suffix, message);
    }
}
