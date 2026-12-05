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
package org.apache.fineract.organisation.teller.service;

/** Prospective explicit ownership; retain legacy inference only for untouched historical rows. */
final class ProductCashMovementSql {

    private ProductCashMovementSql() {}

    static String include(String source, String tx, boolean cashOnly) {
        return " AND (EXISTS (SELECT 1 FROM m_" + source + "_cashier_movement custody WHERE custody.transaction_id=" + tx
                + ".id AND custody.instrument " + (cashOnly ? "='CASH'" : "IN ('CASH','CHEQUE')") + ") OR (NOT " + tx
                + ".cashier_routing_evaluated AND (" + tx + ".payment_detail_id IS NULL OR payType.is_cash_payment=TRUE))) ";
    }
}
