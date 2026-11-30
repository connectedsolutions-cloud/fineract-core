package org.apache.fineract.portfolio.savings.passbook.api;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.savings.passbook.data.SavingsMovementSlipData;
import org.apache.fineract.portfolio.savings.passbook.service.SavingsPassbookReadPlatformService;
import org.springframework.stereotype.Component;

@Path("/v1/savingsaccounts/{accountId}/transactions/{transactionId}/movement-slip")
@Component
@RequiredArgsConstructor
public class SavingsMovementSlipApiResource {

    private final PlatformSecurityContext context;
    private final SavingsPassbookReadPlatformService readPlatformService;

    @GET
    @Produces(MediaType.APPLICATION_JSON)
    public SavingsMovementSlipData movementSlip(@PathParam("accountId") final Long accountId,
            @PathParam("transactionId") final Long transactionId) {
        this.context.authenticatedUser().validateHasReadPermission("SAVINGSACCOUNT");
        return this.readPlatformService.movementSlip(accountId, transactionId);
    }
}
