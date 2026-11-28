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
package org.apache.fineract.portfolio.delinquency.helper;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.apache.fineract.portfolio.delinquency.validator.LoanDelinquencyActionData;
import org.apache.fineract.portfolio.loanaccount.domain.AccountControlStatus;
import org.apache.fineract.portfolio.loanaccount.domain.AccountStatusAction;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanAccountStatusHistory;

public final class AccountControlDelinquencyPauses {

    private AccountControlDelinquencyPauses() {}

    public static List<LoanDelinquencyActionData> including(final Loan loan, final List<LoanDelinquencyActionData> existing) {
        final List<LoanDelinquencyActionData> combined = new ArrayList<>();
        if (existing != null) {
            combined.addAll(existing);
        }
        combined.addAll(pauses(loan, AccountControlStatus.BLOCKED));
        combined.addAll(pauses(loan, AccountControlStatus.FROZEN));
        return combined;
    }

    private static List<LoanDelinquencyActionData> pauses(final Loan loan, final AccountControlStatus status) {
        final List<LoanAccountStatusHistory> events = new ArrayList<>();
        if (loan.getAccountStatusHistory() != null) {
            events.addAll(loan.getAccountStatusHistory());
        }
        events.removeIf(event -> event.getStatus() != status);
        events.sort(Comparator.comparing(LoanAccountStatusHistory::getEffectiveDate).thenComparing(event -> event.getId() == null ? 0L : event.getId()));
        final List<LoanDelinquencyActionData> pauses = new ArrayList<>();
        LocalDate open = null;
        for (final LoanAccountStatusHistory event : events) {
            if (event.getAction() == AccountStatusAction.SET && open == null) {
                open = event.getEffectiveDate();
            } else if (event.getAction() == AccountStatusAction.CLEAR && open != null) {
                pauses.add(new LoanDelinquencyActionData(open, event.getEffectiveDate()));
                open = null;
            }
        }
        if (open != null) {
            pauses.add(new LoanDelinquencyActionData(open, null));
        }
        return pauses;
    }
}
