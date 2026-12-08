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
package org.apache.fineract.portfolio.pendiente.domain;

import jakarta.persistence.EntityManager;
import java.util.List;

public class PendingFlowRepositoryCustomImpl implements PendingFlowRepositoryCustom {

    private final EntityManager entityManager;

    public PendingFlowRepositoryCustomImpl(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<PendingFlow> findCommitteeFundingFlows(Long sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        // EclipseLink does not bind :named parameters in this native query, so Postgres sees a literal colon.
        return entityManager.createNativeQuery("""
                SELECT DISTINCT f.*
                FROM m_pending_flow f
                JOIN m_pending_flow_blueprint b ON b.id = f.pending_flow_blueprint_id
                JOIN m_pending_step s ON s.pending_flow_id = f.id
                WHERE b.name = 'transferencia_efectivo-comite_otrgamiento'
                  AND jsonb_extract_path_text(CAST(s."references" AS jsonb), 'm_sesiones_comite', 'id') = ?1
                ORDER BY f.id
                """, PendingFlow.class).setParameter(1, Long.toString(sessionId)).getResultList();
    }
}
