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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;
import org.apache.fineract.infrastructure.core.domain.ExternalId;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.portfolio.client.domain.Client;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savingsaccountparty.domain.SavingsBeneficiary;
import org.apache.fineract.portfolio.savingsaccountparty.domain.SavingsBeneficiaryRepository;
import org.apache.fineract.portfolio.savingsaccountparty.domain.SavingsWithdrawalParty;
import org.apache.fineract.portfolio.savingsaccountparty.domain.SavingsWithdrawalPartyRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class SavingsWithdrawalPartyServiceTest {

    private SavingsBeneficiaryRepository beneficiaryRepository;
    private SavingsWithdrawalPartyRepository withdrawalPartyRepository;
    private SavingsWithdrawalPartyService service;
    private SavingsAccount account;
    private Client client;

    @BeforeEach
    void setUp() {
        beneficiaryRepository = mock(SavingsBeneficiaryRepository.class);
        withdrawalPartyRepository = mock(SavingsWithdrawalPartyRepository.class);
        service = new SavingsWithdrawalPartyService(beneficiaryRepository, withdrawalPartyRepository);
        account = mock(SavingsAccount.class);
        client = mock(Client.class);
        when(account.getId()).thenReturn(17L);
        when(account.clientId()).thenReturn(8L);
        when(account.getClient()).thenReturn(client);
        when(client.getDisplayName()).thenReturn("Ana Lopez");
        when(client.getExternalId()).thenReturn(new ExternalId("EXT-1"));
    }

    @Test
    void acceptsTheAccountOwnerAndSnapshotsNameAndExternalId() {
        final SavingsWithdrawalParty party = service.resolve(account, "CLIENT", 8L);

        assertThat(party.getPartyType()).isEqualTo("CLIENT");
        assertThat(party.getPartyId()).isEqualTo(8L);
        assertThat(party.getDisplayName()).isEqualTo("Ana Lopez");
        assertThat(party.getIdentification()).isEqualTo("EXT-1");
        service.attach(party, 55L);

        final ArgumentCaptor<SavingsWithdrawalParty> saved = ArgumentCaptor.forClass(SavingsWithdrawalParty.class);
        verify(withdrawalPartyRepository).save(saved.capture());
        assertThat(saved.getValue().getSavingsTransactionId()).isEqualTo(55L);
    }

    @Test
    void acceptsAnActiveBeneficiaryAndSnapshotsNameAndDui() {
        final SavingsBeneficiary beneficiary = new SavingsBeneficiary();
        beneficiary.setGivenName("Luis");
        beneficiary.setSurname("Perez");
        beneficiary.setDui("01234567-8");
        when(beneficiaryRepository.findByIdAndSavingsAccountIdAndActiveTrue(9L, 17L)).thenReturn(Optional.of(beneficiary));

        final SavingsWithdrawalParty party = service.resolve(account, "BENEFICIARY", 9L);

        assertThat(party.getDisplayName()).isEqualTo("Luis Perez");
        assertThat(party.getIdentification()).isEqualTo("01234567-8");
        assertThat(party.getPartyId()).isEqualTo(9L);
    }

    @Test
    void rejectsAClientWhoDoesNotOwnTheAccount() {
        assertThatThrownBy(() -> service.resolve(account, "CLIENT", 99L)).isInstanceOf(PlatformApiDataValidationException.class);
        verify(withdrawalPartyRepository, never()).save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void rejectsABeneficiaryFromAnotherAccount() {
        when(beneficiaryRepository.findByIdAndSavingsAccountIdAndActiveTrue(9L, 17L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.resolve(account, "BENEFICIARY", 9L)).isInstanceOf(PlatformApiDataValidationException.class);
        verify(withdrawalPartyRepository, never()).save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void leavesNoRowWhenTheWithdrawerIsOmitted() {
        assertThat(service.resolve(account, null, null)).isNull();
        service.attach(null, 55L);
        verify(withdrawalPartyRepository, never()).save(org.mockito.ArgumentMatchers.any());
    }
}
