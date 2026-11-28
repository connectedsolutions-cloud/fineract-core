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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.accounting.glaccount.domain.GLAccount;
import org.apache.fineract.accounting.glaccount.domain.GLAccountRepository;
import org.apache.fineract.accounting.journalentry.domain.JournalEntryType;
import org.apache.fineract.accounting.journalentry.service.AccountingProcessorHelper;
import org.apache.fineract.portfolio.loanaccount.data.AccountingBridgeDataDTO;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRepository;
import org.apache.fineract.portfolio.loanaccount.domain.balloon.BalloonComponents;
import org.springframework.stereotype.Service;

/** Split native repayment credits in their original owner; no second cash journal or corrective duplicate posting. */
@Service
@RequiredArgsConstructor
public class BalloonJournalRouting {

    private final LoanTransactionRepository transactions;
    private final GLAccountRepository accounts;
    private final AccountingProcessorHelper helper;
    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();

    public record Split(GLAccount account, BigDecimal amount) {
    }

    private record Key(Long transactionId, Long sourceId, JournalEntryType type) {
    }

    private record Target(GLAccount account, BigDecimal amount) {
    }

    public Scope open(AccountingBridgeDataDTO bridge) {
        Map<Key, List<Target>> routes = new HashMap<>();
        for (var data : bridge.getNewLoanTransactions()) {
            var transaction = transactions.findById(data.getId()).orElse(null);
            if (transaction == null || !transaction.isRepayment()) {
                continue;
            }
            var loan = transaction.getLoan();
            for (var mapping : transaction.getLoanTransactionToRepaymentScheduleMappings()) {
                var operationId = mapping.getLoanRepaymentScheduleInstallment().getBalloonOperationId();
                if (operationId == null) {
                    continue;
                }
                var event = loan.getBalloonOperations().stream().filter(e -> operationId.equals(e.getId())).findFirst()
                        .orElseThrow(() -> BalloonComponents.rule("accounting.owner.missing", "Balloon accounting owner is missing"));
                var target = accounts.findById(event.getReceivableAccountId()).orElseThrow();
                var amounts = List.of(mapping.getPrincipalPortion(loan.getCurrency()).getAmount(),
                        mapping.getInterestPortion(loan.getCurrency()).getAmount(),
                        mapping.getFeeChargesPortion(loan.getCurrency()).getAmount(),
                        mapping.getPenaltyChargesPortion(loan.getCurrency()).getAmount());
                int[] roles = { 2, 7, 8, 9 };
                for (int i = 0; i < roles.length; i++) {
                    if (amounts.get(i).signum() == 0) {
                        continue;
                    }
                    var source = helper.getLinkedGLAccountForLoan(loan.getId(), loan.productId(), roles[i], null);
                    if (source.getId().equals(target.getId())) {
                        continue;
                    }
                    var key = new Key(data.getId(), source.getId(),
                            transaction.isReversed() ? JournalEntryType.DEBIT : JournalEntryType.CREDIT);
                    routes.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new Target(target, amounts.get(i)));
                }
            }
        }
        return new Scope(routes);
    }

    public static List<Split> split(Long transactionId, GLAccount source, JournalEntryType type, BigDecimal amount) {
        var scope = CURRENT.get();
        if (scope == null || transactionId == null) {
            return List.of(new Split(source, amount));
        }
        var key = new Key(transactionId, source.getId(), type);
        var targets = scope.routes.get(key);
        if (targets == null) {
            return List.of(new Split(source, amount));
        }
        BigDecimal remaining = amount;
        List<Split> result = new ArrayList<>();
        for (int i = 0; i < targets.size(); i++) {
            var target = targets.get(i);
            BigDecimal take = remaining.min(target.amount());
            if (take.signum() > 0) {
                result.add(new Split(target.account(), take));
                targets.set(i, new Target(target.account(), target.amount().subtract(take)));
                remaining = remaining.subtract(take);
            }
        }
        if (remaining.signum() > 0) {
            result.add(new Split(source, remaining));
        }
        return result;
    }

    public static final class Scope implements AutoCloseable {

        private final Scope previous;
        private final Map<Key, List<Target>> routes;
        private boolean complete;

        private Scope(Map<Key, List<Target>> routes) {
            previous = CURRENT.get();
            this.routes = routes;
            CURRENT.set(this);
        }

        public void complete() {
            if (routes.values().stream().flatMap(List::stream).anyMatch(t -> t.amount().signum() != 0)) {
                throw BalloonComponents.rule("accounting.unrouted.portion", "Native accounting did not route every balloon allocation");
            }
            complete = true;
        }

        @Override
        public void close() {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}
