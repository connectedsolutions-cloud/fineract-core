package org.apache.fineract.organisation.teller.api;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.organisation.teller.service.LoanSettlementMovementService;
import org.springframework.stereotype.Component;

@Component
@Path("/v1/loans/{loanId}/{route:refund-cashier-session-options|recovery-cashier-session-options}")
@RequiredArgsConstructor
public class LoanSettlementMovementApiResource {

    private final LoanSettlementMovementService movements;

    @GET
    @Produces(MediaType.APPLICATION_JSON)
    public LoanSettlementMovementService.Options options(@PathParam("loanId") Long id) {
        return movements.options(id);
    }

}
