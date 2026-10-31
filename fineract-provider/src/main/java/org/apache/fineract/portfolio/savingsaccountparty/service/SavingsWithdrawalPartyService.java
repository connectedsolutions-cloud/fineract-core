/**
 * Licensed to the Apache Software Foundation (ASF) under one or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information regarding copyright ownership. The ASF licenses this file to you under
 * the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with the License. You may obtain
 * a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the specific
 * language governing permissions and limitations under the License.
 */
package org.apache.fineract.portfolio.savingsaccountparty.service;

import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.data.DataValidatorBuilder;
import org.apache.fineract.infrastructure.core.domain.ExternalId;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.portfolio.client.domain.Client;
import org.apache.fineract.portfolio.savings.SavingsApiConstants;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savingsaccountparty.domain.SavingsBeneficiary;
import org.apache.fineract.portfolio.savingsaccountparty.domain.SavingsBeneficiaryRepository;
import org.apache.fineract.portfolio.savingsaccountparty.domain.SavingsWithdrawalParty;
import org.apache.fineract.portfolio.savingsaccountparty.domain.SavingsWithdrawalPartyRepository;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class SavingsWithdrawalPartyService {

    static final String CLIENT = "CLIENT";
    static final String BENEFICIARY = "BENEFICIARY";

    private final SavingsBeneficiaryRepository beneficiaryRepository;
    private final SavingsWithdrawalPartyRepository withdrawalPartyRepository;

    public void attach(final SavingsWithdrawalParty party, final Long savingsTransactionId) {
        if (party == null) {
            return;
        }
        party.setSavingsTransactionId(savingsTransactionId);
        withdrawalPartyRepository.save(party);
    }

    public SavingsWithdrawalParty resolve(final SavingsAccount account, final String partyType, final Long partyId) {
        final String type = StringUtils.trimToNull(partyType);
        if (type == null && partyId == null) {
            return null;
        }

        final List<ApiParameterError> errors = new ArrayList<>();
        final DataValidatorBuilder validator = new DataValidatorBuilder(errors)
                .resource(SavingsApiConstants.SAVINGS_ACCOUNT_TRANSACTION_RESOURCE_NAME);
        validator.reset().parameter(SavingsApiConstants.withdrawnByPartyTypeParamName).value(type).notBlank()
                .isOneOfTheseValues(CLIENT, BENEFICIARY);
        validator.reset().parameter(SavingsApiConstants.withdrawnByPartyIdParamName).value(partyId).notNull().longGreaterThanZero();
        throwIfErrors(errors);

        if (CLIENT.equals(type)) {
            return clientParty(account, partyId, errors);
        }
        return beneficiaryParty(account, partyId, errors);
    }

    private SavingsWithdrawalParty clientParty(final SavingsAccount account, final Long partyId, final List<ApiParameterError> errors) {
        final Client client = account.getClient();
        if (client == null || !partyId.equals(account.clientId())) {
            rejectParty(errors, SavingsApiConstants.withdrawnByPartyIdParamName, "must.be.account.owner");
        }
        final SavingsWithdrawalParty party = new SavingsWithdrawalParty();
        party.setPartyType(CLIENT);
        party.setPartyId(partyId);
        party.setDisplayName(StringUtils.abbreviate(StringUtils.defaultIfBlank(client.getDisplayName(), "Client " + partyId), 200));
        party.setIdentification(identification(client.getExternalId()));
        return party;
    }

    private SavingsWithdrawalParty beneficiaryParty(final SavingsAccount account, final Long partyId,
            final List<ApiParameterError> errors) {
        final SavingsBeneficiary beneficiary = beneficiaryRepository.findByIdAndSavingsAccountIdAndActiveTrue(partyId, account.getId())
                .orElse(null);
        if (beneficiary == null) {
            rejectParty(errors, SavingsApiConstants.withdrawnByPartyIdParamName, "must.be.active.account.beneficiary");
        }
        final String name = StringUtils.normalizeSpace(
                StringUtils.defaultString(beneficiary.getGivenName()) + " " + StringUtils.defaultString(beneficiary.getSurname()));
        final SavingsWithdrawalParty party = new SavingsWithdrawalParty();
        party.setPartyType(BENEFICIARY);
        party.setPartyId(partyId);
        party.setDisplayName(StringUtils.abbreviate(name, 200));
        party.setIdentification(StringUtils.trimToNull(beneficiary.getDui()));
        return party;
    }

    private String identification(final ExternalId externalId) {
        if (externalId == null || externalId.isEmpty()) {
            return null;
        }
        return StringUtils.abbreviate(externalId.getValue(), 100);
    }

    private void rejectParty(final List<ApiParameterError> errors, final String parameter, final String code) {
        new DataValidatorBuilder(errors).resource(SavingsApiConstants.SAVINGS_ACCOUNT_TRANSACTION_RESOURCE_NAME).reset()
                .parameter(parameter).failWithCode(code);
        throwIfErrors(errors);
    }

    private void throwIfErrors(final List<ApiParameterError> errors) {
        if (!errors.isEmpty()) {
            throw new PlatformApiDataValidationException("validation.msg.validation.errors.exist", "Validation errors exist.", errors);
        }
    }
}
