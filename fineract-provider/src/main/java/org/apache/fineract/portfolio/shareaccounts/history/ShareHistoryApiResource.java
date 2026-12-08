package org.apache.fineract.portfolio.shareaccounts.history;

import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.portfolio.savings.history.SavingsHistoryData;
import org.springframework.stereotype.Component;

@Component
@Path("/v1/accounts/share/{accountId}/history")
@Produces(MediaType.APPLICATION_JSON)
@RequiredArgsConstructor
public class ShareHistoryApiResource {

    private final ShareHistoryReadService history;

    @GET
    public SavingsHistoryData.Page list(@PathParam("accountId") Long accountId,
            @DefaultValue("false") @QueryParam("includeAccruals") boolean includeAccruals,
            @DefaultValue("all") @QueryParam("category") String category, @QueryParam("fromDate") String fromDate,
            @QueryParam("toDate") String toDate, @DefaultValue("0") @QueryParam("offset") int offset,
            @DefaultValue("30") @QueryParam("limit") int limit) {
        return history.list(accountId, includeAccruals, category, fromDate, toDate, offset, limit);
    }

    @GET
    @Path("{eventId}")
    public SavingsHistoryData.Detail detail(@PathParam("accountId") Long accountId, @PathParam("eventId") String eventId) {
        return history.detail(accountId, eventId);
    }
}
