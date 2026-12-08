package org.apache.fineract.portfolio.pendiente.service.builder.builderregistry;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.*;
import org.apache.fineract.accounting.accountingOperations.AvailableAtCashierAccountingHelper;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.organisation.office.domain.OfficeRepositoryWrapper;
import org.apache.fineract.portfolio.comite.domain.*;
import org.apache.fineract.portfolio.comite.service.*;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.service.LoanAssembler;
import org.apache.fineract.portfolio.pendiente.domain.*;
import org.apache.fineract.portfolio.pendiente.service.builder.*;
import org.apache.fineract.portfolio.treasury.service.TreasuryMovementService;
import org.junit.jupiter.api.Test;

class CommitteeFundingPendingGuardTest {

    final SesionComiteRepository sessions = mock(SesionComiteRepository.class);
    final PendingFlowRepository flows = mock(PendingFlowRepository.class);
    final SesionComiteReadPlatformService reads = mock(SesionComiteReadPlatformService.class);
    final LoanAssembler assembler = mock(LoanAssembler.class);
    final AvailableAtCashierAccountingHelper accounting = mock(AvailableAtCashierAccountingHelper.class);
    final TreasuryMovementService treasury = mock(TreasuryMovementService.class);
    final TransferenciaEfectivoComiteBuilder builder = new TransferenciaEfectivoComiteBuilder(sessions, mock(FromJsonHelper.class),
            accounting, reads, assembler, mock(OfficeRepositoryWrapper.class), treasury, mock(LoanCommitteeFundingService.class), flows);

    @Test
    void duplicateCompletedOrActiveFundingIsRejectedUnderSessionLock() {
        var session = mock(SesionComite.class, RETURNS_DEEP_STUBS);
        when(session.getOffice().getId()).thenReturn(1L);
        when(sessions.findForFundingUpdate(19L)).thenReturn(Optional.of(session));
        var flow = mock(PendingFlow.class);
        when(flow.getId()).thenReturn(6L);
        when(flows.findCommitteeFundingFlows(19L)).thenReturn(List.of(flow));
        var request = mock(PendingFlowBuildRequest.class);
        when(request.getReferenceLong("sesionComiteId")).thenReturn(19L);
        var context = mock(PendingFlowBuildContext.class, RETURNS_DEEP_STUBS);
        when(context.getCurrentUser().getOffice().getId()).thenReturn(1L);
        var error = assertThrows(RuntimeException.class, () -> builder.build(mock(PendingFlowBlueprint.class), request, context));
        assertTrue(error.getMessage().contains("6"));
        verify(sessions).findForFundingUpdate(19L);
        verifyNoInteractions(accounting, treasury);
    }

    @Test
    void noncashOnlySessionCannotCreateCashFunding() {
        var session = mock(SesionComite.class, RETURNS_DEEP_STUBS);
        when(session.getOffice().getId()).thenReturn(1L);
        when(session.getStatus()).thenReturn("applied");
        when(sessions.findForFundingUpdate(19L)).thenReturn(Optional.of(session));
        when(reads.retrieveApprovedLoanIds(19L, 1L)).thenReturn(List.of(10L));
        var loan = mock(Loan.class, RETURNS_DEEP_STUBS);
        when(loan.getDisbursalMethodPaymentType().getIsCashPayment()).thenReturn(false);
        when(assembler.assembleFrom(10L)).thenReturn(loan);
        var request = mock(PendingFlowBuildRequest.class);
        when(request.getReferenceLong("sesionComiteId")).thenReturn(19L);
        var context = mock(PendingFlowBuildContext.class, RETURNS_DEEP_STUBS);
        when(context.getCurrentUser().getOffice().getId()).thenReturn(1L);
        assertThrows(IllegalArgumentException.class, () -> builder.build(mock(PendingFlowBlueprint.class), request, context));
        verifyNoInteractions(accounting, treasury);
    }
}
