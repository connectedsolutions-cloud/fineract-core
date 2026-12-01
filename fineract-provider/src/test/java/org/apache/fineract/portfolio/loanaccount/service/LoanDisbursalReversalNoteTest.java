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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.apache.fineract.accounting.journalentry.service.LoanDisbursalReversalContext;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.note.domain.Note;
import org.apache.fineract.portfolio.note.domain.NoteRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

class LoanDisbursalReversalNoteTest {

    @Test
    void keepsMaximumReasonIntactAndStoresRecoveryEvidenceSeparately() {
        var service = mock(LoanWritePlatformServiceJpaRepositoryImpl.class, CALLS_REAL_METHODS);
        var repository = mock(NoteRepository.class);
        ReflectionTestUtils.setField(service, "noteRepository", repository);
        var loan = mock(Loan.class);
        when(loan.getId()).thenReturn(1L);
        var command = mock(JsonCommand.class);
        String reason = "a".repeat(1000);
        when(command.stringValueOfParameterNamed("note")).thenReturn(reason);
        when(command.stringValueOfParameterNamed("recoveryReference")).thenReturn("BANK-RETURN-1");
        var changes = new HashMap<String, Object>();
        try (var context = LoanDisbursalReversalContext.open(1L, LocalDate.of(2026, 12, 1), Set.of(), Map.of(), Set.of())) {
            ReflectionTestUtils.invokeMethod(service, "createNote", loan, command, changes);
        }
        var notes = ArgumentCaptor.forClass(Note.class);
        verify(repository, times(2)).save(notes.capture());
        assertTrue(notes.getAllValues().stream().allMatch(n -> n.getNote().length() <= 1000));
        assertTrue(notes.getAllValues().stream().anyMatch(n -> reason.equals(n.getNote())));
        assertTrue(notes.getAllValues().stream().anyMatch(n -> n.getNote().contains("BANK-RETURN-1")));
        assertEquals("2026-12-01", changes.get("reversalDate"));
    }
}
