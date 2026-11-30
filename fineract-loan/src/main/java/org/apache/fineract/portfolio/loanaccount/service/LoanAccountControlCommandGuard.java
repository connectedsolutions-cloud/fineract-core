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
import org.apache.fineract.commands.domain.CommandWrapper;
import org.apache.fineract.commands.service.LoanCommandGuard;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepository;
import org.apache.fineract.portfolio.loanaccount.exception.LoanNotFoundException;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class LoanAccountControlCommandGuard implements LoanCommandGuard {

    private final LoanRepository loanRepository;
    private final PlatformSecurityContext context;

    @Override
    public void validate(final CommandWrapper wrapper) {
        final Long loanId = wrapper.getLoanId() != null ? wrapper.getLoanId()
                : ("LOAN".equals(wrapper.getEntityName()) ? wrapper.getEntityId() : null);
        if (loanId == null) {
            return;
        }
        final Loan loan = this.loanRepository.findById(loanId).orElse(null);
        if (loan == null) {
            return;
        }
        if (loan.isRestricted() && this.context.authenticatedUser().hasNotPermissionForAnyOf("ALL_FUNCTIONS", "READ_RESTRICTED_LOAN")) {
            throw new LoanNotFoundException(loanId);
        }
        if (loan.isBlocked() && !"UNBLOCK".equals(wrapper.getActionName())) {
            loan.rejectServicingWhileBlocked();
        }
    }
}
