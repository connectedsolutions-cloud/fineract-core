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

import lombok.RequiredArgsConstructor;
import org.apache.fineract.accounting.journalentry.service.JournalEntryWritePlatformService;
import org.apache.fineract.investor.domain.ExternalAssetOwner;
import org.apache.fineract.investor.domain.ExternalAssetOwnerTransfer;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class LoanJournalEntryPosterImpl implements LoanJournalEntryPoster {

    private final JournalEntryWritePlatformService journalEntryWritePlatformService;
    private final org.apache.fineract.portfolio.comite.domain.LoanCommitteeFundingRepository committeeFunding;

    private boolean committeeCashAlreadyPosted(LoanTransaction transaction) {
        if (!transaction.isDisbursement() || transaction.getId() == null || !committeeFunding.ownsCashDisbursal(transaction.getId())) {
            return false;
        }
        var detail = transaction.getPaymentDetail();
        if (transaction.getCashierId() == null || detail == null || detail.getPaymentType() == null
                || !Boolean.TRUE.equals(detail.getPaymentType().getIsCashPayment())) {
            throw new org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException(
                    "error.msg.loan.committee.payout.provenance.invalid",
                    "Committee cash payout ownership requires a cash payment and cashier");
        }
        return true;
    }

    @Override
    public void postJournalEntriesForLoanTransaction(final LoanTransaction loanTransaction, final boolean isAccountTransfer,
            final boolean isLoanToLoanTransfer) {
        if (committeeCashAlreadyPosted(loanTransaction)) {
            return;
        }
        this.journalEntryWritePlatformService.createJournalEntriesForLoanTransaction(loanTransaction, isAccountTransfer,
                isLoanToLoanTransfer);
    }

    @Override
    public void postJournalEntriesForLoanTransaction(final LoanTransaction loanTransaction, final boolean isAccountTransfer,
            final boolean isLoanToLoanTransfer, final Long overrideLoanTransactionIdForGL) {
        if (committeeCashAlreadyPosted(loanTransaction)) {
            return;
        }
        this.journalEntryWritePlatformService.createJournalEntriesForLoanTransaction(loanTransaction, isAccountTransfer,
                isLoanToLoanTransfer, overrideLoanTransactionIdForGL);
    }

    @Override
    public void postJournalEntriesForExternalOwnerTransfer(final Loan loan, final Object externalAssetOwnerTransfer,
            final Object previousOwner) {
        // Cast to proper types
        final ExternalAssetOwnerTransfer transfer = (ExternalAssetOwnerTransfer) externalAssetOwnerTransfer;
        final ExternalAssetOwner prevOwner = (ExternalAssetOwner) previousOwner;
        this.journalEntryWritePlatformService.createJournalEntriesForExternalOwnerTransfer(loan, transfer, prevOwner);
    }
}
