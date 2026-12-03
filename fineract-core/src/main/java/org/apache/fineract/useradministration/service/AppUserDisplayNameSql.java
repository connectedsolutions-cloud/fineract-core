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
package org.apache.fineract.useradministration.service;

/**
 * SQL expression for {@link org.apache.fineract.useradministration.domain.AppUser#getDisplayName()}.
 * The staff alias must be a left join of {@code m_staff} on {@code staffAlias.id = userAlias.staff_id}.
 */
public final class AppUserDisplayNameSql {

    private AppUserDisplayNameSql() {}

    public static String expression(final String userAlias, final String staffAlias) {
        return "COALESCE(NULLIF(TRIM(" + staffAlias + ".display_name), ''), NULLIF(TRIM(CONCAT(COALESCE(" + userAlias
                + ".firstname, ''), ' ', COALESCE(" + userAlias + ".lastname, ''))), ''), " + userAlias + ".username)";
    }
}
