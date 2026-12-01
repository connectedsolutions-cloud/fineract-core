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
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.loanaccount.service.LoanDisbursalReversalService;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Path("/v1/loans")
public class LoanDisbursalReversalApiResource {

    private final LoanDisbursalReversalService reversals;
    private final PlatformSecurityContext security;

    @GET
    @Path("{loanId}/disbursal-undo-preview")
    @Produces(MediaType.APPLICATION_JSON)
    public String preview(@PathParam("loanId") Long loanId, @QueryParam("lastTranche") boolean lastTranche,
            @QueryParam("transactionDate") String transactionDate) {
        security.authenticatedUser().validateHasReadPermission("LOAN");
        return new Gson().toJson(reversals.preview(loanId, lastTranche, transactionDate));
    }
}
