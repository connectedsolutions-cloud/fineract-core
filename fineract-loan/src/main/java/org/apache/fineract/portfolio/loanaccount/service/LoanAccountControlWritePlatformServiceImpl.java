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

import com.google.gson.reflect.TypeToken;
import java.lang.reflect.Type;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResultBuilder;
import org.apache.fineract.infrastructure.core.data.DataValidatorBuilder;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepositoryWrapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class LoanAccountControlWritePlatformServiceImpl implements LoanAccountControlWritePlatformService {

    private static final String EFFECTIVE_DATE = "effectiveDate";
    private static final String REASON = "reason";
    private static final Set<String> SUPPORTED_PARAMETERS = Set.of(EFFECTIVE_DATE, "dateFormat", "locale", REASON);
    private static final Type REQUEST_TYPE = new TypeToken<Map<String, Object>>() {}.getType();

    private final LoanRepositoryWrapper loanRepository;
    private final LoanProvisionHoldService loanProvisionHoldService;

    @Override
    @Transactional
    public CommandProcessingResult block(final Long loanId, final JsonCommand command) {
        final ParsedChange change = parse(command, "loan.block", true);
        final Loan loan = loadActiveLoan(loanId, "block");
        if (loan.isBlocked()) {
            throw rule("error.msg.loan.block.loan.is.already.blocked", "The loan is already blocked.");
        }
        if (loan.isFrozen() || loan.isRestricted()) {
            throw rule("error.msg.loan.block.another.account.control.is.active",
                    "Clear the current account status before blocking the loan.");
        }
        rejectClosedBoundary(loan, change.effectiveDate(), "block");
        loan.block(change.effectiveDate(), change.reason());
        final CommandProcessingResult result = save(command, loan, change, "isBlocked", "blockedOn", "blockReason");
        this.loanProvisionHoldService.capture(loan.getId(), change.effectiveDate());
        return result;
    }

    @Override
    @Transactional
    public CommandProcessingResult unblock(final Long loanId, final JsonCommand command) {
        final ParsedChange change = parse(command, "loan.unblock", false);
        final Loan loan = loadActiveLoan(loanId, "unblock");
        if (!loan.isBlocked()) {
            throw rule("error.msg.loan.unblock.loan.is.not.blocked", "The loan is not blocked.");
        }
        rejectClosedBoundary(loan, change.effectiveDate(), "unblock");
        if (loan.getBlockedOn() != null && change.effectiveDate().isBefore(loan.getBlockedOn())) {
            throw rule("error.msg.loan.unblock.effective.date.before.block",
                    "The unblock effective date cannot be before the block date.");
        }
        loan.unblock(change.effectiveDate(), change.reason());
        this.loanProvisionHoldService.release(loan.getId());
        return save(command, loan, change, "isBlocked", "unblockedOn", "blockReason");
    }

    @Override
    @Transactional
    public CommandProcessingResult restrict(final Long loanId, final JsonCommand command) {
        final ParsedChange change = parse(command, "loan.restrict", false);
        final Loan loan = loadActiveLoan(loanId, "restrict");
        if (loan.isRestricted()) {
            throw rule("error.msg.loan.restrict.loan.is.already.restricted", "The loan is already restricted.");
        }
        if (loan.isFrozen() || loan.isBlocked()) {
            throw rule("error.msg.loan.restrict.another.account.control.is.active",
                    "Clear the current account status before restricting the loan.");
        }
        rejectClosedBoundary(loan, change.effectiveDate(), "restrict");
        loan.restrict(change.effectiveDate(), change.reason());
        return save(command, loan, change, "isRestricted", "restrictedOn", "restrictionReason");
    }

    @Override
    @Transactional
    public CommandProcessingResult unrestrict(final Long loanId, final JsonCommand command) {
        final ParsedChange change = parse(command, "loan.unrestrict", false);
        final Loan loan = loadActiveLoan(loanId, "unrestrict");
        if (!loan.isRestricted()) {
            throw rule("error.msg.loan.unrestrict.loan.is.not.restricted", "The loan is not restricted.");
        }
        rejectClosedBoundary(loan, change.effectiveDate(), "unrestrict");
        if (loan.getRestrictedOn() != null && change.effectiveDate().isBefore(loan.getRestrictedOn())) {
            throw rule("error.msg.loan.unrestrict.effective.date.before.restriction",
                    "The unrestrict effective date cannot be before the restriction date.");
        }
        loan.unrestrict(change.effectiveDate(), change.reason());
        return save(command, loan, change, "isRestricted", "unrestrictedOn", "restrictionReason");
    }

    private ParsedChange parse(final JsonCommand command, final String resource, final boolean reasonRequired) {
        command.checkForUnsupportedParameters(REQUEST_TYPE, command.parsedJson().toString(), SUPPORTED_PARAMETERS);
        final LocalDate effectiveDate = command.localDateValueOfParameterNamed(EFFECTIVE_DATE);
        final String reason = StringUtils.trimToNull(command.stringValueOfParameterNamedAllowingNull(REASON));
        final DataValidatorBuilder validator = new DataValidatorBuilder().resource(resource);
        validator.reset().parameter(EFFECTIVE_DATE).value(effectiveDate).notNull()
                .validateDateBeforeOrEqual(DateUtils.getBusinessLocalDate());
        if (reasonRequired) {
            validator.reset().parameter(REASON).value(reason).notBlank().notExceedingLengthOf(500);
        } else {
            validator.reset().parameter(REASON).value(reason).ignoreIfNull().notExceedingLengthOf(500);
        }
        validator.throwValidationErrors();
        return new ParsedChange(effectiveDate, reason);
    }

    private Loan loadActiveLoan(final Long loanId, final String action) {
        final Loan loan = loanRepository.findOneWithNotFoundDetection(loanId, true);
        if (!loan.getStatus().isActive()) {
            throw rule("error.msg.loan." + action + ".loan.is.not.active", "Only an active loan can change this account status.");
        }
        return loan;
    }

    private void rejectClosedBoundary(final Loan loan, final LocalDate effectiveDate, final String action) {
        if (loan.getLastClosedBusinessDate() != null && !effectiveDate.isAfter(loan.getLastClosedBusinessDate())) {
            throw rule("error.msg.loan." + action + ".effective.date.before.closed.boundary",
                    "The effective date must be after the loan's last closed business date.");
        }
    }

    private CommandProcessingResult save(final JsonCommand command, final Loan loan, final ParsedChange change, final String flagName,
            final String dateName, final String reasonName) {
        loanRepository.saveAndFlush(loan);
        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("accountControlStatus", loan.getAccountControlStatus().name());
        changes.put(flagName, "isBlocked".equals(flagName) ? loan.isBlocked() : loan.isRestricted());
        changes.put(dateName, change.effectiveDate());
        changes.put(reasonName, change.reason());
        return new CommandProcessingResultBuilder().withCommandId(command.commandId()).withEntityId(loan.getId())
                .withEntityExternalId(loan.getExternalId()).withOfficeId(loan.getOfficeId()).withClientId(loan.getClientId())
                .withGroupId(loan.getGroupId()).withLoanId(loan.getId()).with(changes).build();
    }

    private static GeneralPlatformDomainRuleException rule(final String code, final String message) {
        return new GeneralPlatformDomainRuleException(code, message);
    }

    private record ParsedChange(LocalDate effectiveDate, String reason) {
    }
}
