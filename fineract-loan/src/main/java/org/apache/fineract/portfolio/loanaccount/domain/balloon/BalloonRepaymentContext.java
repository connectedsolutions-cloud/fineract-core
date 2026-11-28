/**
 * Licensed to the Apache Software Foundation (ASF) under one or more contributor license agreements.
 * See the NOTICE file distributed with this work for additional information regarding copyright ownership.
 * The ASF licenses this file to you under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed under the License is
 * distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
 */
package org.apache.fineract.portfolio.loanaccount.domain.balloon;

/** Carries a validated explicit target through the native repayment command; always restored by try-with-resources. */
public final class BalloonRepaymentContext implements AutoCloseable {

    private static final ThreadLocal<Long> TARGET = new ThreadLocal<>();
    private final Long previous;

    private BalloonRepaymentContext(Long operationId) {
        previous = TARGET.get();
        TARGET.set(operationId);
    }

    public static BalloonRepaymentContext target(Long operationId) {
        return new BalloonRepaymentContext(operationId);
    }

    public static Long current() {
        return TARGET.get();
    }

    @Override
    public void close() {
        if (previous == null) {
            TARGET.remove();
        } else {
            TARGET.set(previous);
        }
    }
}
