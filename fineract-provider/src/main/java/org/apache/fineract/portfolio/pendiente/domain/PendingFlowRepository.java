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

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PendingFlowRepository extends JpaRepository<PendingFlow, Long>, JpaSpecificationExecutor<PendingFlow> {

    @Query("SELECT pf FROM PendingFlow pf WHERE pf.creator.id = :userId ORDER BY pf.creationDate DESC")
    List<PendingFlow> findByCreatorIdOrderByCreationDateDesc(@Param("userId") Long userId);

    List<PendingFlow> findByStatusOrderByCreationDateDesc(String status);

    List<PendingFlow> findByPendingFlowBlueprintIdOrderByCreationDateDesc(Long blueprintId);

    /**
     * EclipseLink leaves a named parameter inside {@code CAST(:name AS type)} unbound, so Postgres sees a literal colon.
     * Bind the session id as text and compare it directly.
     */
    @Query(value = "SELECT DISTINCT f.* FROM m_pending_flow f JOIN m_pending_flow_blueprint b ON b.id=f.pending_flow_blueprint_id JOIN m_pending_step s ON s.pending_flow_id=f.id WHERE b.name='transferencia_efectivo-comite_otrgamiento' AND jsonb_extract_path_text(CAST(s.references AS jsonb),'m_sesiones_comite','id') = :sessionId ORDER BY f.id", nativeQuery = true)
    List<PendingFlow> findCommitteeFundingFlowsBySessionText(@Param("sessionId") String sessionId);

    default List<PendingFlow> findCommitteeFundingFlows(Long sessionId) {
        return findCommitteeFundingFlowsBySessionText(sessionId == null ? null : Long.toString(sessionId));
    }

}
