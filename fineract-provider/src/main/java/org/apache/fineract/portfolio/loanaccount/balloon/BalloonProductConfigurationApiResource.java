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
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Path("/v1/loanproducts/{productId}/balloon-configuration")
public class BalloonProductConfigurationApiResource {

    private final LoanBalloonService service;

    @GET
    public String read(@PathParam("productId") Long productId) {
        return LoanBalloonService.JSON.toJson(service.productConfiguration(productId));
    }

    @PUT
    public String configure(@PathParam("productId") Long productId, String body) {
        return LoanBalloonService.JSON
                .toJson(service.configure(productId, LoanBalloonService.JSON.fromJson(body, LoanBalloonService.Configuration.class)));
    }
}
