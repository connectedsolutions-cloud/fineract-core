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

/** Source-exact operational migration must preserve the supplied historical instrument. */
public final class PaymentDefaultsContext {

    private static final ThreadLocal<Boolean> SUPPRESSED = new ThreadLocal<>();

    private PaymentDefaultsContext() {}

    public static boolean isSuppressed() {
        return Boolean.TRUE.equals(SUPPRESSED.get());
    }

    public static <T> T withoutDefaults(Supplier<T> action) {
        boolean previous = isSuppressed();
        SUPPRESSED.set(true);
        try {
            return action.get();
        } finally {
            if (previous)
                SUPPRESSED.set(true);
            else
                SUPPRESSED.remove();
        }
    }
}
