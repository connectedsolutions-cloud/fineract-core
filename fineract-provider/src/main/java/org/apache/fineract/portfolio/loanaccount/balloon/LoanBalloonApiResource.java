/**
 * Licensed to the Apache Software Foundation (ASF) under one or more contributor license agreements.
 * See the NOTICE file distributed with this work for additional information regarding copyright ownership.
 * The ASF licenses this file to you under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the License is
 * distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
 */
package org.apache.fineract.portfolio.loanaccount.balloon;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Path("/v1/loans/{loanId}/balloons")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class LoanBalloonApiResource {

    private final LoanBalloonService service;

    @GET

    public String read(@PathParam("loanId") Long loanId) {
        return LoanBalloonService.JSON.toJson(service.read(loanId));
    }

    @POST
    @Path("quote")
    public String quote(@PathParam("loanId") Long loanId, String body) {
        return LoanBalloonService.JSON
                .toJson(service.quote(loanId, LoanBalloonService.JSON.fromJson(body, LoanBalloonService.Request.class)));
    }

    @POST

    public String submit(@PathParam("loanId") Long loanId, String body) {
        return LoanBalloonService.JSON
                .toJson(service.submit(loanId, LoanBalloonService.JSON.fromJson(body, LoanBalloonService.Request.class)));
    }

    @POST
    @Path("{operationId}")
    public String command(@PathParam("loanId") Long loanId, @PathParam("operationId") Long operationId,
            @QueryParam("command") String command, String body) {
        return LoanBalloonService.JSON.toJson(switch (command == null ? "" : command) {
            case "validate" ->
                service.validate(loanId, operationId, LoanBalloonService.JSON.fromJson(body, LoanBalloonService.Validation.class));
            case "reject" -> service.cancel(loanId, operationId, true);
            case "cancel" -> service.cancel(loanId, operationId, false);
            case "reverse" -> service.reverse(loanId, operationId, reason(body));
            default -> throw org.apache.fineract.portfolio.loanaccount.domain.balloon.BalloonComponents.rule("command.invalid",
                    "Unsupported balloon command");
        });
    }

    private String reason(String body) {
        var value = LoanBalloonService.JSON.fromJson(body, com.google.gson.JsonObject.class);
        return value == null || !value.has("reason") || value.get("reason").isJsonNull() ? null : value.get("reason").getAsString();
    }

    @POST
    @Path("{operationId}/payment-preview")
    public String paymentPreview(@PathParam("loanId") Long loanId, @PathParam("operationId") Long operationId, String body) {
        return LoanBalloonService.JSON.toJson(service.paymentPreview(loanId, operationId,
                LoanBalloonService.JSON.fromJson(body, LoanBalloonService.PaymentRequest.class)));
    }

}
