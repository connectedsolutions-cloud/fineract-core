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
package org.apache.fineract.portfolio.paymentdetail.service;

import java.util.function.Supplier;
import org.apache.fineract.infrastructure.core.api.JsonCommand;

/** Native-command selection; scoped through maker/checker execution and always cleared. */
public final class CashierRoutingContext {

    private static final ThreadLocal<Long> SELECTED = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> INTERNAL = new ThreadLocal<>();

    public static boolean isInternalSettlement() {
        return Boolean.TRUE.equals(INTERNAL.get());
    }

    public static <T> T internalSettlement(Supplier<T> action) {
        Boolean before = INTERNAL.get();
        INTERNAL.set(true);
        try {
            return action.get();
        } finally {
            if (before == null)
                INTERNAL.remove();
            else
                INTERNAL.set(before);
        }
    }

    private CashierRoutingContext() {}

    public static Long requested() {
        return SELECTED.get();
    }

    public static <T> T execute(JsonCommand command, Supplier<T> action) {
        Long previous = SELECTED.get();
        Long selected = command.parameterExists("cashierId") ? command.longValueOfParameterNamed("cashierId") : null;
        if (selected == null)
            SELECTED.remove();
        else
            SELECTED.set(selected);
        try {
            return action.get();
        } finally {
            if (previous == null)
                SELECTED.remove();
            else
                SELECTED.set(previous);
        }
    }
}
