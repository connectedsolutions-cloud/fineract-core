/**
 * Licensed to the Apache Software Foundation (ASF) under one or more contributor license agreements.
 * See the NOTICE file distributed with this work for additional information regarding copyright ownership.
 * The ASF licenses this file to you under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the License is
 * distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
 */
package org.apache.fineract.portfolio.loanaccount.balloon;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.accounting.cutoff.AccountingCutoffPolicyService;
import org.apache.fineract.accounting.glaccount.domain.GLAccountRepository;
import org.apache.fineract.accounting.journalentry.domain.JournalEntry;
import org.apache.fineract.accounting.journalentry.domain.JournalEntryType;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.accounting.journalentry.service.GlVoucherWriteService;
import org.apache.fineract.accounting.journalentry.service.JournalEntryPersistenceService;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.balloon.BalloonComponents;
import org.apache.fineract.portfolio.loanaccount.domain.balloon.LoanBalloonOperation;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class LoanBalloonAccounting {

    private final AccountingProcessorHelper helper;
    private final GLAccountRepository accounts;
    private final GlVoucherWriteService vouchers;
    private final JournalEntryPersistenceService persistence;
    private final org.apache.fineract.accounting.journalentry.domain.JournalEntryRepository journals;
    private final AccountingCutoffPolicyService cutoff;

    public Map<String, Long> sourceAccounts(Loan loan) {
        var result = new LinkedHashMap<String, Long>();
        result.put("principal", helper.getLinkedGLAccountForLoan(loan.getId(), loan.productId(), 2, null).getId());
        result.put("interest", helper.getLinkedGLAccountForLoan(loan.getId(), loan.productId(), 7, null).getId());
        result.put("fee", helper.getLinkedGLAccountForLoan(loan.getId(), loan.productId(), 8, null).getId());
        result.put("penalty", helper.getLinkedGLAccountForLoan(loan.getId(), loan.productId(), 9, null).getId());
        return result;
    }

    public List<Map<String, Object>> preview(Loan loan, Long receivableId, BalloonComponents amount) {
        var source = sourceAccounts(loan);
        var result = new ArrayList<Map<String, Object>>();
        var net = new LinkedHashMap<Long, BigDecimal>();
        net.merge(receivableId, amount.total(), BigDecimal::add);
        var portions = Map.of("principal", amount.principal(), "interest", amount.interest(), "fee", amount.fee(), "penalty",
                amount.penalty());
        for (var name : List.of("principal", "interest", "fee", "penalty")) {
            if (portions.get(name).signum() > 0) {
                line(source.get(name), "CREDIT", portions.get(name));
                net.merge(source.get(name), portions.get(name).negate(), BigDecimal::add);
            }
        }
        line(receivableId, "DEBIT", amount.total());
        for (var entry : net.entrySet()) {
            if (entry.getValue().signum() != 0) {
                result.add(line(entry.getKey(), entry.getValue().signum() > 0 ? "DEBIT" : "CREDIT", entry.getValue().abs()));
            }
        }
        return result;
    }

    private Map<String, Object> line(Long accountId, String type, BigDecimal amount) {
        var account = accounts.findById(accountId).orElseThrow();
        if (account.isDisabled() || account.isHeaderAccount() || !Integer.valueOf(1).equals(account.getType())) {
            throw BalloonComponents.rule("carrying.account.invalid", "Every carrying receivable must be an active detail-level asset GL");
        }
        return Map.of("accountId", accountId, "accountCode", account.getGlCode(), "accountName", account.getName(), "type", type, "amount",
                amount);
    }

    public void create(LoanBalloonOperation event) {
        Loan loan = event.getLoan();
        cutoff.assertJournalPersistenceAllowed(event.getEffectiveDate());
        helper.checkForBranchClosures(helper.getLatestClosureByBranch(loan.getOfficeId()), event.getEffectiveDate());
        String transactionId = "BLN" + event.getId();
        Map<Long, BigDecimal> net = new LinkedHashMap<>();
        net.merge(event.getReceivableAccountId(), event.plan().components().total(), BigDecimal::add);
        var amounts = event.plan().components();
        var portions = Map.of("principal", amounts.principal(), "interest", amounts.interest(), "fee", amounts.fee(), "penalty",
                amounts.penalty());
        for (var name : portions.keySet()) {
            net.merge(event.sourceAccounts().get(name), portions.get(name).negate(), BigDecimal::add);
        }
        if (net.values().stream().allMatch(a -> a.signum() == 0)) {
            event.setJournalTransactionId(null);
            return;
        }
        var voucher = vouchers.createNative("BALLOON_RESTRUCTURE", "Balloon CxC restructuring: " + event.getName(),
                "LOAN_BALLOON_OPERATION", event.getId().toString());
        for (var line : net.entrySet()) {
            if (line.getValue().signum() == 0) {
                continue;
            }
            var account = accounts.findById(line.getKey()).orElseThrow();
            var entry = JournalEntry.createNew(loan.getOffice(), null, account, loan.getCurrencyCode(), transactionId, false,
                    event.getEffectiveDate(), line.getValue().signum() > 0 ? JournalEntryType.DEBIT : JournalEntryType.CREDIT,
                    line.getValue().abs(), "Noncash balloon restructuring", 1, loan.getId(), null, null, null, null, null,
                    loan.getDimensions());
            entry.setVoucher(voucher);
            entry.setJournalNumberGroupKey("BALLOON|" + event.getId());
            persistence.saveAndFlush(entry);
        }
        event.setJournalTransactionId(transactionId);
    }

    public void reverse(LoanBalloonOperation event) {
        Loan loan = event.getLoan();
        var date = org.apache.fineract.infrastructure.core.service.DateUtils.getBusinessLocalDate();
        cutoff.assertJournalPersistenceAllowed(date);
        helper.checkForBranchClosures(helper.getLatestClosureByBranch(loan.getOfficeId()), event.getEffectiveDate());
        if (event.getJournalTransactionId() == null) {
            return;
        }
        var originals = journals.findJournalEntries(event.getJournalTransactionId(), 1);
        if (originals.isEmpty() && !event.sourceAccounts().values().stream().allMatch(event.getReceivableAccountId()::equals)) {
            throw BalloonComponents.rule("reversal.journal.missing", "Original balloon journal entries are missing");
        }
        var reversalVoucher = originals.isEmpty() ? null
                : vouchers.createReversal(originals.getFirst().getVoucher(), "4", "Balloon CxC reversal", "BALLOON_RESTRUCTURE_REVERSAL");
        for (var original : originals) {
            var type = original.isDebitEntry() ? JournalEntryType.CREDIT : JournalEntryType.DEBIT;
            var counter = JournalEntry.createNew(original.getOffice(), original.getPaymentDetail(), original.getGlAccount(),
                    original.getCurrencyCode(), "BLNR" + event.getId(), false, date, type, original.getAmount(),
                    "Balloon reversal: " + event.getReversalReason(), 1, loan.getId(), null, null, null, null, null,
                    original.getDimensions());
            counter.setVoucher(reversalVoucher);
            counter.setJournalNumberGroupKey("BALLOON-REVERSAL|" + event.getId());
            persistence.saveAndFlush(counter);
            original.setReversed(true);
            original.setReversalJournalEntry(counter);
            persistence.saveAndFlush(original);
        }
    }
}
