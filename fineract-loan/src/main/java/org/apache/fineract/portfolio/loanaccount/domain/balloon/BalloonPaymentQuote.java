/**
 * Licensed to the Apache Software Foundation (ASF) under one or more contributor license agreements.
 * See the NOTICE file distributed with this work for additional information regarding copyright ownership.
 * The ASF licenses this file to you under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the License is
 * distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
 */
package org.apache.fineract.portfolio.loanaccount.domain.balloon;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.HexFormat;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;

/** Binds the cash amount and target to the exact native debt state reviewed by the collector. */
public final class BalloonPaymentQuote {

    private BalloonPaymentQuote() {}

    public static String fingerprint(Loan loan, Long balloonId, LocalDate date, BigDecimal amount) {
        StringBuilder state = new StringBuilder().append(loan.getId()).append('|').append(balloonId).append('|').append(date).append('|')
                .append(amount.stripTrailingZeros().toPlainString()).append('|').append(loan.getStatus());
        loan.getRepaymentScheduleInstallments().stream()
                .sorted(Comparator.comparing(LoanRepaymentScheduleInstallment::getInstallmentNumber))
                .forEach(p -> state.append('|').append(p.getInstallmentNumber()).append(':').append(p.getDueDate()).append(':')
                        .append(p.getBalloonOperationId()).append(':').append(BalloonComponents.outstanding(p, loan.getCurrency())));
        loan.getLoanTransactions().stream().sorted(Comparator.comparing(t -> t.getId() == null ? 0L : t.getId()))
                .forEach(t -> state.append('|').append(t.getId()).append(':').append(t.isReversed()));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(state.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
