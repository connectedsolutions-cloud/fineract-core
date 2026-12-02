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
package org.apache.fineract.portfolio.loanaccount.api;

import com.google.gson.Gson;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.commands.service.CommandWrapperBuilder;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.loanaccount.service.LoanRecoveryReceiptService;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Path("/v1/loans")
public class LoanRecoveryReceiptApiResource {

    private final LoanRecoveryReceiptService receipts;
    private final PlatformSecurityContext security;
    private final PortfolioCommandSourceWritePlatformService commands;
    private final org.apache.fineract.infrastructure.core.serialization.DefaultToApiJsonSerializer<org.apache.fineract.infrastructure.core.data.CommandProcessingResult> serializer;

    @GET
    @Path("{loanId}/recovery-receipts")
    @Produces(MediaType.APPLICATION_JSON)
    public String read(@PathParam("loanId") Long loanId) {
        security.authenticatedUser().validateHasReadPermission("LOAN");
        return new Gson().toJson(receipts.read(loanId, null));
    }

    @GET
    @Path("{loanId}/recovery-proof-transactions")
    @Produces(MediaType.APPLICATION_JSON)
    public String proofs(@PathParam("loanId") Long loanId, @QueryParam("transactionDate") String date,
            @QueryParam("lastTranche") boolean lastTranche) {
        security.authenticatedUser().validateHasReadPermission("LOAN");
        return new Gson().toJson(receipts.read(loanId, date, lastTranche));
    }

    @POST
    @Path("{loanId}/recovery-receipts")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public String create(@PathParam("loanId") Long loanId, String json) {
        return serializer
                .serialize(commands.logCommandSource(new CommandWrapperBuilder().recordRecoveryReceipt(loanId).withJson(json).build()));
    }
}
