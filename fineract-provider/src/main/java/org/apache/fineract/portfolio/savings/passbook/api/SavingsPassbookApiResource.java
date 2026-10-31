package org.apache.fineract.portfolio.savings.passbook.api;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.commands.domain.CommandWrapper;
import org.apache.fineract.commands.service.CommandWrapperBuilder;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.serialization.DefaultToApiJsonSerializer;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.savings.passbook.data.PassbookPrintPlanData;
import org.apache.fineract.portfolio.savings.passbook.data.SavingsMovementSlipData;
import org.apache.fineract.portfolio.savings.passbook.data.SavingsPassbookData;
import org.apache.fineract.portfolio.savings.passbook.service.SavingsPassbookReadPlatformService;
import org.springframework.stereotype.Component;

@Path("/v1")
@Component
@RequiredArgsConstructor
public class SavingsPassbookApiResource {

    private final PlatformSecurityContext context;
    private final SavingsPassbookReadPlatformService readPlatformService;
    private final PortfolioCommandSourceWritePlatformService commandsSourceWritePlatformService;
    private final DefaultToApiJsonSerializer<SavingsPassbookData> toApiJsonSerializer;

    @GET
    @Path("savingsaccounts/{accountId}/passbooks/template")
    @Produces({ MediaType.APPLICATION_JSON })
    public Map<String, Object> template(@PathParam("accountId") final Long accountId) {
        this.context.authenticatedUser().validateHasReadPermission("SAVINGSPASSBOOK");
        return this.readPlatformService.template(accountId);
    }

    @GET
    @Path("savingsaccounts/{accountId}/passbooks")
    @Produces({ MediaType.APPLICATION_JSON })
    public List<SavingsPassbookData> list(@PathParam("accountId") final Long accountId) {
        this.context.authenticatedUser().validateHasReadPermission("SAVINGSPASSBOOK");
        return this.readPlatformService.list(accountId);
    }

    @GET
    @Path("savingsaccounts/{accountId}/passbooks/{passbookId}")
    @Produces({ MediaType.APPLICATION_JSON })
    public SavingsPassbookData retrieve(@PathParam("accountId") final Long accountId, @PathParam("passbookId") final Long passbookId) {
        this.context.authenticatedUser().validateHasReadPermission("SAVINGSPASSBOOK");
        return this.readPlatformService.retrieve(accountId, passbookId);
    }

    @GET
    @Path("savingsaccounts/{accountId}/passbooks/{passbookId}/printable-transactions")
    @Produces({ MediaType.APPLICATION_JSON })
    public PassbookPrintPlanData preview(@PathParam("accountId") final Long accountId, @PathParam("passbookId") final Long passbookId,
            @QueryParam("startPage") final Integer startPage, @QueryParam("startLine") final Integer startLine) {
        this.context.authenticatedUser().validateHasReadPermission("SAVINGSPASSBOOK");
        return this.readPlatformService.preview(accountId, passbookId, startPage, startLine);
    }

    @GET
    @Path("savingspassbooks")
    @Produces({ MediaType.APPLICATION_JSON })
    public SavingsPassbookData findByNumber(@QueryParam("passbookNumber") final String passbookNumber) {
        this.context.authenticatedUser().validateHasReadPermission("SAVINGSPASSBOOK");
        return this.readPlatformService.findByNumber(passbookNumber);
    }

    @GET
    @Path("savingsaccounts/{accountId}/transactions/{transactionId}/movement-slip")
    @Produces({ MediaType.APPLICATION_JSON })
    public SavingsMovementSlipData movementSlip(@PathParam("accountId") final Long accountId,
            @PathParam("transactionId") final Long transactionId) {
        this.context.authenticatedUser().validateHasReadPermission("SAVINGSACCOUNT");
        return this.readPlatformService.movementSlip(accountId, transactionId);
    }

    @POST
    @Path("savingsaccounts/{accountId}/passbooks")
    @Consumes({ MediaType.APPLICATION_JSON })
    @Produces({ MediaType.APPLICATION_JSON })
    public String issue(@PathParam("accountId") final Long accountId, @QueryParam("command") final String command,
            final String apiRequestBodyAsJson) {
        final CommandWrapper wrapper = new CommandWrapperBuilder().savingsPassbookIssue(accountId)
                .withJson(StringUtils.defaultString(apiRequestBodyAsJson)).build();
        if (!"issue".equalsIgnoreCase(command)) {
            throw new GeneralPlatformDomainRuleException("error.msg.savings.passbook.command.invalid", "Unsupported command " + command);
        }
        final CommandProcessingResult result = this.commandsSourceWritePlatformService.logCommandSource(wrapper);
        return this.toApiJsonSerializer.serialize(result);
    }

    @POST
    @Path("savingsaccounts/{accountId}/passbooks/{passbookId}")
    @Consumes({ MediaType.APPLICATION_JSON })
    @Produces({ MediaType.APPLICATION_JSON })
    public String command(@PathParam("accountId") final Long accountId, @PathParam("passbookId") final Long passbookId,
            @QueryParam("command") final String command, final String apiRequestBodyAsJson) {
        final String action = switch (StringUtils.defaultString(command)) {
            case "replace" -> "REPLACE";
            case "markFull" -> "MARKFULL";
            case "deactivate" -> "DEACTIVATE";
            case "correctCursor" -> "CORRECTCURSOR";
            case "commitPrint" -> "PRINT";
            default -> throw new GeneralPlatformDomainRuleException("error.msg.savings.passbook.command.invalid",
                    "Unsupported command " + command);
        };
        final CommandWrapper wrapper = new CommandWrapperBuilder().savingsPassbookCommand(accountId, passbookId, action)
                .withJson(StringUtils.defaultString(apiRequestBodyAsJson)).build();
        final CommandProcessingResult result = this.commandsSourceWritePlatformService.logCommandSource(wrapper);
        return this.toApiJsonSerializer.serialize(result);
    }
}
