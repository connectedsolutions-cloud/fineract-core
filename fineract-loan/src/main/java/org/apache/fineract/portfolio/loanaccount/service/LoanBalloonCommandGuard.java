/**
 * Licensed to the Apache Software Foundation (ASF) under one or more contributor license agreements.
 * See the NOTICE file distributed with this work for additional information regarding copyright ownership.
 * The ASF licenses this file to you under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the License is
 * distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
 */
package org.apache.fineract.portfolio.loanaccount.service;

import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.commands.domain.CommandWrapper;
import org.apache.fineract.commands.service.LoanCommandGuard;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepository;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRepository;
import org.apache.fineract.portfolio.loanaccount.domain.balloon.BalloonAccrualPolicy;
import org.apache.fineract.portfolio.loanaccount.domain.balloon.BalloonComponents;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class LoanBalloonCommandGuard implements LoanCommandGuard {

    private final LoanRepository loans;
    private final LoanTransactionRepository transactions;

    @Override
    public void validate(CommandWrapper wrapper) {
        Long id = wrapper.getLoanId();
        if (id == null) {
            return;
        }
        var loan = loans.findById(id).orElse(null);
        if (loan == null) {
            return;
        }
        var events = BalloonAccrualPolicy.executed(loan);
        if (events.isEmpty()) {
            return;
        }
        if ("ADJUST".equals(wrapper.getActionName()) && "LOAN".equals(wrapper.getEntityName())) {
            var transaction = transactions.findById(wrapper.getEntityId()).orElseThrow();
            if (events.stream().anyMatch(e -> e.getAfterTransactionId() != null && transaction.getId() <= e.getAfterTransactionId())) {
                throw BalloonComponents.rule("adjustment.before.restructuring",
                        "Reverse the balloon before adjusting a transaction that precedes it");
            }
            var json = com.google.gson.JsonParser.parseString(wrapper.getJson()).getAsJsonObject();
            if (json.has("transactionAmount") && !json.get("transactionAmount").isJsonNull()
                    && json.get("transactionAmount").getAsBigDecimal().signum() > 0) {
                throw BalloonComponents.rule("payment.replacement.requires.review",
                        "Undo the payment, then record its correction with an explicit payment allocation");
            }
            return;
        }
        if (!"LOAN".equals(wrapper.getEntityName()) || !Set
                .of("REPAYMENT", "FREEZE", "UNFREEZE", "BLOCK", "UNBLOCK", "RESTRICT", "UNRESTRICT").contains(wrapper.getActionName())) {
            throw BalloonComponents.rule("servicing.requires.balloon.support",
                    "This action is not yet compatible with the loan's balloon restructuring history");
        }
    }
}
