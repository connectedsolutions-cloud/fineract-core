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
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.accounting.common.AccountingConstants.FinancialActivity;
import org.apache.fineract.accounting.cutoff.AccountingCutoffPolicyService;
import org.apache.fineract.accounting.financialactivityaccount.domain.FinancialActivityAccountRepositoryWrapper;
import org.apache.fineract.accounting.glaccount.domain.GLAccount;
import org.apache.fineract.accounting.glaccount.domain.GLAccountRepository;
import org.apache.fineract.accounting.journalentry.domain.*;
import org.apache.fineract.accounting.journalentry.service.*;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResultBuilder;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.teller.domain.*;
import org.apache.fineract.portfolio.loanaccount.domain.*;
import org.apache.fineract.portfolio.treasury.domain.TreasuryBankAccountRepository;
import org.apache.fineract.portfolio.treasury.service.TreasuryMovementService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Real incoming recovery receipts, followed by once-only clearing allocation during native undo. */
@Service
@RequiredArgsConstructor
public class LoanRecoveryReceiptService {

    private final LoanRecoveryReceiptRepository receipts;
    private final LoanRecoveryReceiptAllocationRepository allocations;
    private final LoanRepository loans;
    private final GLAccountRepository accounts;
    private final JournalEntryRepository journals;
    private final JournalEntryPersistenceService persistence;
    private final GlVoucherWriteService vouchers;
    private final AccountingProcessorHelper helper;
    private final FinancialActivityAccountRepositoryWrapper mappings;
    private final AccountingCutoffPolicyService cutoff;
    private final PlatformSecurityContext security;
    private final CashierRepository cashiers;
    private final CashierTransactionRepository cashierTransactions;
    private final TreasuryBankAccountRepository banks;
    private final TreasuryMovementService treasury;
    private final org.apache.fineract.portfolio.treasury.domain.TreasuryMovementLinkRepository treasuryLinks;
    private final EntityManager entityManager;

    public record RecoveryPlan(List<LoanDisbursalReversalContext.RecoveryAllocation> allocations, BigDecimal restoredAmount,
            BigDecimal unrecordedAmount, String fingerprint, List<String> blockers) {

        public static RecoveryPlan empty() {
            return new RecoveryPlan(List.of(), BigDecimal.ZERO, BigDecimal.ZERO, "", List.of());
        }
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> read(Long loanId, String dateText) {
        return read(loanId, dateText, null);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> read(Long loanId, String dateText, Boolean lastTranche) {
        Loan loan = access(loanId);
        List<LoanTransaction> nativeTxs = loan.getLoanTransactions().stream().filter(t -> !t.isReversed() && t.isDisbursement())
                .sorted(Comparator.comparing(LoanTransaction::getId)).toList();
        Set<Long> origins = lastTranche == null ? Set.of()
                : Boolean.TRUE.equals(lastTranche) ? nativeTxs.isEmpty() ? Set.of() : Set.of(nativeTxs.getLast().getId())
                        : nativeTxs.stream().map(LoanTransaction::getId).collect(Collectors.toSet());
        LocalDate date = parseDate(dateText);
        return receipts.findByLoanIdOrderByIdAsc(loanId).stream().filter(r -> !r.getReceiptDate().isAfter(date)).map(r -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", r.getId());
            row.put("source", "LOAN_RECOVERY_RECEIPT");
            row.put("loanId", r.getLoanId());
            row.put("date", r.getReceiptDate().toString());
            row.put("nativeDisbursalTransactionId", r.getNativeDisbursalTransactionId());
            row.put("nativeAttemptTransactionId", r.getNativeAttemptTransactionId());
            row.put("amount", r.getAmount());
            row.put("consumedAmount", r.getConsumedAmount());
            row.put("unconsumedAmount", r.remaining());
            row.put("currencyCode", r.getCurrencyCode());
            row.put("instrument", r.getInstrument());
            row.put("status", r.getStatus());
            row.put("reference", r.getReference());
            row.put("note", r.getNote());
            row.put("cashierId", r.getCashierId());
            row.put("bankAccountId", r.getBankAccountId());
            row.put("cashierTransactionId", r.getCashierTransactionId());
            row.put("voucherId", r.getVoucherId());
            row.put("transactionId", r.getJournalTransactionId());
            row.put("refNum", r.getJournalTransactionId() == null ? null
                    : journals.findReferenceNumbersByTransactionId(r.getJournalTransactionId()).stream().findFirst().orElse(null));
            row.put("bankReference", r.getBankAccountId() == null ? null : r.getReference());
            row.put("bankMovementId", treasuryLinks.findByLinkTypeAndEntityId("loan_recovery_receipt", r.getId())
                    .map(l -> l.getMovement().getId()).orElse(null));
            List<String> blocked = new ArrayList<>();
            if (!r.received()) blocked.add("cheque.pending.clearance");
            if (r.remaining().signum() <= 0) blocked.add("receipt.already.consumed");
            if (lastTranche != null && (origins.isEmpty() || !Objects.equals(firstActiveOrigin(loan), r.getNativeAttemptTransactionId())))
                blocked.add("receipt.different.disbursal.scope");
            blocked.addAll(accountingIssues(r));
            row.put("eligible", blocked.isEmpty());
            row.put("blockers", blocked);
            row.put("allocations",
                    allocations.findByReceiptIdOrderByIdAsc(r.getId()).stream()
                            .map(a -> Map.of("undoDate", a.getUndoDate().toString(), "amount", a.getAmount(), "voucherId", a.getVoucherId(),
                                    "debitJournalId", a.getDebitJournalId(), "creditJournalId", a.getCreditJournalId()))
                            .toList());
            return row;
        }).toList();
    }

    @Transactional
    public CommandProcessingResult record(Long loanId, JsonCommand command) {
        security.authenticatedUser().validateHasPermissionTo("RECORDRECOVERYRECEIPT_LOAN");
        Loan loan = loans.findAllByIdForRefinancingUpdate(List.of(loanId)).stream().findFirst().orElseThrow();
        entityManager.refresh(loan, LockModeType.PESSIMISTIC_WRITE);
        access(loanId);
        String externalId = required(command, "externalId", 100), instrument = required(command, "instrument", 20);
        String reference = required(command, "reference", 100), note = required(command, "note", 1000);
        BigDecimal amount = command.bigDecimalValueOfParameterNamed("amount");
        LocalDate date = command.localDateValueOfParameterNamed("transactionDate");
        if (date == null) date = DateUtils.getBusinessLocalDate();
        Long cashierId = command.longValueOfParameterNamed("cashierId"), bankId = command.longValueOfParameterNamed("bankAccountId");
        if (!Boolean.TRUE.equals(command.booleanObjectValueOfParameterNamed("custodyConfirmed")))
            throw rule("custody.required", "Confirm actual receipt custody");
        var duplicate = receipts.findByExternalId(externalId);
        if (duplicate.isPresent()) {
            var old = duplicate.get();
            if (!loanId.equals(old.getLoanId()) || !instrument.equals(old.getInstrument()) || amount == null
                    || amount.compareTo(old.getAmount()) != 0 || !date.equals(old.getReceiptDate()) || !reference.equals(old.getReference())
                    || !note.equals(old.getNote()) || !Objects.equals(cashierId, old.getCashierId())
                    || !Objects.equals(bankId, old.getBankAccountId()))
                throw rule("retry.conflict", "Receipt externalId belongs to another request");
            return result(loan, old);
        }
        if (loan.isTopup()) throw rule("refinancing.owner.required", "Use the existing refinance cash-return owner");
        LoanTransaction nativeTx = loan.getLoanTransactions().stream().filter(t -> !t.isReversed() && t.isDisbursement())
                .max(Comparator.comparing(LoanTransaction::getId))
                .orElseThrow(() -> rule("native.disbursal.required", "A native disbursal is required"));
        if (!loan.getStatus().isActive() || !Set.of("CASH", "CHEQUE", "BANK_TRANSFER").contains(instrument) || amount == null
                || amount.signum() <= 0 || amount.stripTrailingZeros().scale() > loan.getCurrency().getDigitsAfterDecimal()
                || date.isBefore(nativeTx.getTransactionDate()) || date.isAfter(DateUtils.getBusinessLocalDate()))
            throw rule("invalid.receipt", "Receipt must have a positive currency-precision amount and a valid date after disbursal");
        Cashier cashier = null;
        GLAccount asset = null, clearing = null;
        if (Set.of("CASH", "CHEQUE").contains(instrument)) {
            if (bankId != null) throw rule("cash.bank.conflict", "Cash/cheque receipts use a cashier rather than a bank account");
            if (cashierId == null) throw rule("cashier.required", "Select the receiving cashier session");
            cashier = activeCashier(loan, date, cashierId);
            cashierId = cashier.getId();
            if ("CASH".equals(instrument)) asset = validAccount(
                    mappings.findByFinancialActivityTypeWithNotFoundDetection(FinancialActivity.CASH_AT_TELLER.getValue()).getGlAccount(),
                    1);
        } else {
            if (bankId == null || cashierId != null)
                throw rule("bank.required", "A receiving bank account is required for a bank transfer");
            var bank = banks.findById(bankId).orElseThrow(() -> rule("bank.missing", "Bank account not found"));
            if (!bank.isActive() || !loan.getCurrencyCode().equals(bank.getCurrencyCode())
                    || bank.getOffice() != null && !loan.getOfficeId().equals(bank.getOffice().getId()))
                throw rule("bank.invalid", "Receiving bank must match loan office/currency");
            asset = validAccount(bank.getGlAccount(), 1);
        }
        boolean pending = "CHEQUE".equals(instrument);
        if (!pending) {
            clearing = recoveryClearing();
            cutoff.assertJournalPersistenceAllowed(date);
            helper.checkForBranchClosures(helper.getLatestClosureByBranch(loan.getOfficeId()), date);
        }
        LoanRecoveryReceipt receipt = new LoanRecoveryReceipt();
        receipt.setLoanId(loanId);
        receipt.setNativeDisbursalTransactionId(nativeTx.getId());
        receipt.setNativeAttemptTransactionId(firstActiveOrigin(loan));
        receipt.setOfficeId(loan.getOfficeId());
        receipt.setCurrencyCode(loan.getCurrencyCode());
        receipt.setReceiptDate(date);
        receipt.setAmount(amount);
        receipt.setInstrument(instrument);
        receipt.setStatus(pending ? "PENDING_CLEARANCE" : "BANK_TRANSFER".equals(instrument) ? "CONFIRMED" : "RECEIVED");
        receipt.setCashierId(cashierId);
        receipt.setBankAccountId(bankId);
        receipt.setReference(reference);
        receipt.setNote(note);
        receipt.setExternalId(externalId);
        receipt.setCreatedBy(security.authenticatedUser().getId());
        if (!pending) {
            receipt.setAssetAccountId(asset.getId());
            receipt.setClearingAccountId(clearing.getId());
        }
        receipts.saveAndFlush(receipt);
        if (!pending) {
            String tx = "LREC" + receipt.getId();
            GlVoucher voucher = vouchers.createNative("LOAN_RECOVERY_RECEIPT", "Recepción de recuperación de desembolso",
                    "LOAN_RECOVERY_RECEIPT", receipt.getId().toString());
            entry(loan, voucher, tx, date, asset, JournalEntryType.DEBIT, amount, "Recovery receipt " + receipt.getId());
            entry(loan, voucher, tx, date, clearing, JournalEntryType.CREDIT, amount, "Recovery receipt " + receipt.getId());
            receipt.setVoucherId(voucher.getId());
            receipt.setJournalTransactionId(tx);
            if (cashier != null) {
                var cash = CashierTransaction
                        .createBalanceTransaction(cashier, 103, amount, date, loan.getCurrencyCode(),
                                "Loan recovery receipt #" + receipt.getId() + "; " + reference)
                        .setEntityType("loan account").setEntityId(loanId);
                cashierTransactions.saveAndFlush(cash);
                receipt.setCashierTransactionId(cash.getId());
            }
            if (bankId != null) treasury.recordNative("loan_disbursal_recovery", TreasuryMovementService.DIRECTION_DEBIT, bankId,
                    loan.getOfficeId(), amount, loan.getCurrencyCode(), date, tx, "loan_recovery_receipt", receipt.getId(),
                    "Loan recovery receipt " + receipt.getId() + "; " + reference, reference);
        }
        receipts.saveAndFlush(receipt);
        return result(loan, receipt);
    }

    public void lock(Long loanId) {
        for (var receipt : receipts.findByLoanIdOrderByIdAsc(loanId)) {
            entityManager.refresh(receipt, LockModeType.PESSIMISTIC_WRITE);
            if (receipt.received() && receipt.remaining().signum() > 0 && receipt.getJournalTransactionId() != null) {
                var ids = receiptEntries(receipt).stream().map(JournalEntry::getId).sorted().toList();
                if (!ids.isEmpty()) journals.findAllByIdForDisbursalReversalUpdate(ids)
                        .forEach(j -> entityManager.refresh(j, LockModeType.PESSIMISTIC_WRITE));
            }
        }
    }

    /** Allocation is financial reconciliation and independent of the operator's optional proof selection. */
    public RecoveryPlan plan(Loan loan, List<LoanTransaction> selected, List<JournalEntry> originals, LocalDate date) {
        Map<Long, LoanTransaction> nativeTxs = selected.stream().filter(LoanTransaction::isDisbursement)
                .collect(Collectors.toMap(LoanTransaction::getId, t -> t));
        Long attempt = firstActiveOrigin(loan);
        List<LoanRecoveryReceipt> candidates = receipts.findByLoanIdOrderByIdAsc(loan.getId()).stream().filter(r -> attempt != null
                && attempt.equals(r.getNativeAttemptTransactionId()) && !nativeTxs.isEmpty() && r.received() && r.remaining().signum() > 0)
                .toList();
        List<String> blockers = new ArrayList<>();
        Map<Long, Long> sources = new HashMap<>();
        Map<Long, BigDecimal> originCapacity = new HashMap<>();
        for (Long id : nativeTxs.keySet()) {
            Map<Long, BigDecimal> credits = new HashMap<>();
            for (var j : originals)
                if (id.equals(j.getLoanTransactionId()) && j.getGlAccount().getType() == 1) {
                    credits.merge(j.getGlAccount().getId(), j.isDebitEntry() ? j.getAmount().negate() : j.getAmount(), BigDecimal::add);
                }
            var funds = credits.entrySet().stream().filter(e -> e.getValue().signum() > 0).toList();
            if (funds.size() == 1) {
                sources.put(id, funds.getFirst().getKey());
                originCapacity.put(id, funds.getFirst().getValue());
            } else if (!candidates.isEmpty()) blockers.add("recovery.original.fund.source.ambiguous");
        }
        Map<Long, BigDecimal> accountCapacity = new HashMap<>();
        for (Long source : new HashSet<>(sources.values()))
            accountCapacity.put(source,
                    originals.stream().filter(j -> source.equals(j.getGlAccount().getId()))
                            .map(j -> j.isDebitEntry() ? j.getAmount().negate() : j.getAmount()).reduce(BigDecimal.ZERO, BigDecimal::add)
                            .max(BigDecimal.ZERO));
        BigDecimal total = accountCapacity.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        List<LoanDisbursalReversalContext.RecoveryAllocation> result = new ArrayList<>();
        for (var receipt : candidates) {
            var issues = accountingIssues(receipt);
            if (!issues.isEmpty()) {
                blockers.addAll(issues);
                continue;
            }
            if (receipt.getReceiptDate().isAfter(date)) {
                blockers.add("recovery.receipt.after.undo.date");
                continue;
            }
            BigDecimal receiptRoom = receipt.remaining();
            for (Long origin : nativeTxs.keySet().stream().sorted().toList()) {
                Long source = sources.get(origin);
                if (source == null) continue;
                BigDecimal take = receiptRoom.min(originCapacity.getOrDefault(origin, BigDecimal.ZERO))
                        .min(accountCapacity.getOrDefault(source, BigDecimal.ZERO));
                if (take.signum() > 0) {
                    result.add(new LoanDisbursalReversalContext.RecoveryAllocation(receipt.getId(), origin, take, source,
                            receipt.getReference(), receipt.getInstrument(), receipt.getReceiptDate()));
                    receiptRoom = receiptRoom.subtract(take);
                    originCapacity.put(origin, originCapacity.get(origin).subtract(take));
                    accountCapacity.put(source, accountCapacity.get(source).subtract(take));
                }
            }
        }
        BigDecimal remainder = accountCapacity.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        String fingerprint = candidates
                .stream().map(r -> r.getId() + ":" + r.getVersion() + ":" + r.getAmount() + ":" + r.getConsumedAmount() + ":"
                        + r.getStatus() + ":" + r.getReceiptDate() + ":" + r.getNativeAttemptTransactionId() + ":"
                        + r.getClearingAccountId() + ":" + receiptEntries(r).stream().map(j -> j.getId() + ":" + j.getType() + ":"
                                + j.getAmount() + ":" + j.isReversed() + ":" + j.getGlAccount().getId()).collect(Collectors.joining(",")))
                .collect(Collectors.joining(";"));
        return new RecoveryPlan(List.copyOf(result), total, remainder, fingerprint, List.copyOf(blockers));
    }

    private Long firstActiveOrigin(Loan loan) {
        return loan.getLoanTransactions().stream().filter(t -> !t.isReversed() && t.isDisbursement()).map(LoanTransaction::getId)
                .min(Long::compareTo).orElse(null);
    }

    public void assertNoOutstandingReceipts(Long loanId) {
        if (receipts.findByLoanIdOrderByIdAsc(loanId).stream().anyMatch(r -> r.remaining().signum() > 0))
            throw rule("new.disbursal.blocked", "Resolve existing recovery receipts before making a new native disbursal");
    }

    public Long validateProof(Long loanId, Long proofId, LocalDate date, Set<Long> selectedOrigins) {
        if (proofId == null) return null;
        var receipt = receipts.findById(proofId).orElseThrow(() -> rule("proof.missing", "Recovery proof not found"));
        if (!loanId.equals(receipt.getLoanId())) throw rule("proof.ineligible", "Recovery proof belongs to another loan");
        entityManager.refresh(receipt, LockModeType.PESSIMISTIC_WRITE);
        if (!loanId.equals(receipt.getLoanId()) || receipt.getReceiptDate().isAfter(date) || !receipt.received()
                || receipt.remaining().signum() <= 0 || selectedOrigins.isEmpty()
                || !Objects.equals(firstActiveOrigin(access(loanId)), receipt.getNativeAttemptTransactionId())
                || !accountingIssues(receipt).isEmpty())
            throw rule("proof.ineligible", "Select a preceding, received, unconsumed proof associated with this loan");
        return proofId;
    }

    public void apply(Loan loan, LoanDisbursalReversalContext context) {
        for (var allocation : context.recoveryAllocations()) {
            if (allocations.existsByReceiptIdAndUndoHashAndNativeDisbursalTransactionId(allocation.receiptId(), context.undoHash(),
                    allocation.nativeDisbursalTransactionId()))
                throw rule("receipt.already.allocated", "This receipt has already been allocated to this undo");
            var receipt = receipts.findById(allocation.receiptId()).orElseThrow();
            entityManager.refresh(receipt, LockModeType.PESSIMISTIC_WRITE);
            if (!receipt.getLoanId().equals(loan.getId()) || !receipt.received() || receipt.remaining().compareTo(allocation.amount()) < 0)
                throw rule("receipt.changed", "Recovery receipt allocation changed; reload preview");
            if (!accountingIssues(receipt).isEmpty())
                throw rule("receipt.accounting.changed", "Original recovery receipt accounting changed; controlled review is required");
            var clearing = validAccount(accounts.findById(receipt.getClearingAccountId()).orElseThrow(), 2);
            var source = validAccount(accounts.findById(allocation.fundSourceAccountId()).orElseThrow(), 1);
            cutoff.assertJournalPersistenceAllowed(context.date());
            helper.checkForBranchClosures(helper.getLatestClosureByBranch(loan.getOfficeId()), context.date());
            var voucher = vouchers.createNative("LOAN_RECOVERY_ALLOCATION", "Aplicación de recuperación al deshacer desembolso",
                    "LOAN_RECOVERY_RECEIPT", receipt.getId().toString());
            String tx = "LRA" + receipt.getId() + "-" + allocation.nativeDisbursalTransactionId();
            var debit = entry(loan, voucher, tx, context.date(), clearing, JournalEntryType.DEBIT, allocation.amount(),
                    "Recovery allocation for native undo");
            var credit = entry(loan, voucher, tx, context.date(), source, JournalEntryType.CREDIT, allocation.amount(),
                    "Recovery allocation for native undo");
            var applied = new LoanRecoveryReceiptAllocation();
            applied.setReceiptId(receipt.getId());
            applied.setUndoHash(context.undoHash());
            applied.setNativeDisbursalTransactionId(allocation.nativeDisbursalTransactionId());
            applied.setUndoDate(context.date());
            applied.setAmount(allocation.amount());
            applied.setFundSourceAccountId(source.getId());
            applied.setVoucherId(voucher.getId());
            applied.setDebitJournalId(debit.getId());
            applied.setCreditJournalId(credit.getId());
            applied.setCreatedBy(security.authenticatedUser().getId());
            allocations.saveAndFlush(applied);
            receipt.setConsumedAmount(receipt.getConsumedAmount().add(allocation.amount()));
            receipts.saveAndFlush(receipt);
        }
    }

    private List<JournalEntry> receiptEntries(LoanRecoveryReceipt receipt) {
        return receipt.getJournalTransactionId() == null ? List.of() : journals.findJournalEntries(receipt.getJournalTransactionId(), 1);
    }

    private List<String> accountingIssues(LoanRecoveryReceipt receipt) {
        if (!receipt.received()) return List.of();
        List<JournalEntry> source = receiptEntries(receipt);
        if (receipt.getVoucherId() == null || source.size() != 2
                || source.stream().anyMatch(j -> j.isReversed() || !receipt.getLoanId().equals(j.getEntityId())
                        || !receipt.getOfficeId().equals(j.getOffice().getId()) || !receipt.getCurrencyCode().equals(j.getCurrencyCode())
                        || j.getAmount().compareTo(receipt.getAmount()) != 0 || j.getVoucher() == null
                        || !receipt.getVoucherId().equals(j.getVoucher().getId()))
                || source.stream().filter(j -> j.isDebitEntry() && receipt.getAssetAccountId().equals(j.getGlAccount().getId()))
                        .count() != 1
                || source.stream().filter(j -> !j.isDebitEntry() && receipt.getClearingAccountId().equals(j.getGlAccount().getId()))
                        .count() != 1)
            return List.of("recovery.receipt.accounting.changed");
        return List.of();
    }

    private JournalEntry entry(Loan loan, GlVoucher voucher, String tx, LocalDate date, GLAccount account, JournalEntryType type,
            BigDecimal amount, String description) {
        // Recovery receipts are not loan repayments or loan_transaction accounting. Ownership is the receipt/allocation
        // FK.
        var entry = JournalEntry.createNew(loan.getOffice(), null, account, loan.getCurrencyCode(), tx, false, date, type, amount,
                description, 1, loan.getId(), null, null, null, null, null, loan.getDimensions());
        entry.setVoucher(voucher);
        entry.setJournalNumberGroupKey(tx);
        return persistence.saveAndFlush(entry);
    }

    private Cashier activeCashier(Loan loan, LocalDate date, Long requested) {
        var staff = security.authenticatedUser().getStaff();
        if (staff == null || !date.equals(DateUtils.getBusinessLocalDate()))
            throw rule("cashier.required", "Cash/cheque custody requires the current business date and assigned cashier");
        LocalTime time = DateUtils.getOffsetDateTimeOfTenant().toLocalTime();
        var active = cashiers.findByStaffIdForRefinancingUpdate(staff.getId()).stream()
                .filter(c -> c.getTeller().getOffice().getId().equals(loan.getOfficeId()) && c.getTeller().getStatus() == 300
                        && c.getClosingBalance() == null && !date.isBefore(c.getStartDate())
                        && (c.getEndDate() == null || !date.isAfter(c.getEndDate()))
                        && (c.getTeller().getStartDate() == null || !date.isBefore(c.getTeller().getStartDate()))
                        && (c.getTeller().getEndDate() == null || !date.isAfter(c.getTeller().getEndDate()))
                        && (Boolean.TRUE.equals(c.getIsFullDay())
                                || c.getStartTime() != null && !time.isBefore(LocalTime.parse(c.getStartTime()))
                                        && (c.getEndTime() == null || !time.isAfter(LocalTime.parse(c.getEndTime())))))
                .toList();
        if (active.size() != 1 || requested != null && !requested.equals(active.getFirst().getId()))
            throw rule("cashier.required", "Exactly one matching open cashier session in the loan office is required");
        return active.getFirst();
    }

    private GLAccount recoveryClearing() {
        GLAccount account;
        try {
            account = mappings
                    .findByFinancialActivityTypeWithNotFoundDetection(FinancialActivity.LOAN_DISBURSAL_RECOVERY_CLEARING.getValue())
                    .getGlAccount();
        } catch (org.apache.fineract.accounting.financialactivityaccount.exception.FinancialActivityAccountNotFoundException ex) {
            throw rule("clearing.mapping.required",
                    "Configure Loan disbursal recovery clearing as an enabled detail liability account before recording a cash or bank receipt");
        }
        if (account == null || account.isDisabled() || !account.isDetailAccount() || account.getType() != 2) {
            throw rule("clearing.mapping.required",
                    "Configure Loan disbursal recovery clearing as an enabled detail liability account before recording a cash or bank receipt");
        }
        return account;
    }

    private GLAccount validAccount(GLAccount account, int type) {
        if (account == null || account.isDisabled() || !account.isDetailAccount() || account.getType() != type)
            throw rule("mapping.invalid", "Configure an enabled detail account of the required type");
        return account;
    }

    private LocalDate parseDate(String text) {
        try {
            return text == null || text.isBlank() ? DateUtils.getBusinessLocalDate() : LocalDate.parse(text);
        } catch (DateTimeParseException ex) {
            throw rule("date.invalid", "Use an ISO date");
        }
    }

    private Loan access(Long id) {
        var loan = loans.findById(id).orElseThrow();
        if (!loan.getOffice().getHierarchy().startsWith(security.authenticatedUser().getOffice().getHierarchy()))
            throw rule("office.denied", "Loan outside operator office scope");
        return loan;
    }

    private String required(JsonCommand command, String field, int length) {
        String value = command.stringValueOfParameterNamed(field);
        if (value == null || value.isBlank() || value.length() > length) throw rule("field.required", "Required bounded field: " + field);
        return value;
    }

    private CommandProcessingResult result(Loan loan, LoanRecoveryReceipt receipt) {
        return new CommandProcessingResultBuilder().withLoanId(loan.getId()).withEntityId(receipt.getId()).withOfficeId(loan.getOfficeId())
                .with(Map.of("receiptId", receipt.getId(), "status", receipt.getStatus(), "instrument", receipt.getInstrument())).build();
    }

    private static GeneralPlatformDomainRuleException rule(String code, String message) {
        return new GeneralPlatformDomainRuleException("error.msg.loan.recovery.receipt." + code, message);
    }
}
