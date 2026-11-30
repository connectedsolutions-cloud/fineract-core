package org.apache.fineract.portfolio.savings.passbook.api;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.savings.passbook.data.SavingsPassbookData;
import org.apache.fineract.portfolio.savings.passbook.service.SavingsPassbookReadPlatformService;
import org.springframework.stereotype.Component;

@Path("/v1/savingspassbooks")
@Component
@RequiredArgsConstructor
public class SavingsPassbookLookupApiResource {

    private final PlatformSecurityContext context;
    private final SavingsPassbookReadPlatformService readPlatformService;

    @GET
    @Produces(MediaType.APPLICATION_JSON)
    public SavingsPassbookData findByNumber(@QueryParam("passbookNumber") final String passbookNumber) {
        this.context.authenticatedUser().validateHasReadPermission("SAVINGSPASSBOOK");
        return this.readPlatformService.findByNumber(passbookNumber);
    }
}
