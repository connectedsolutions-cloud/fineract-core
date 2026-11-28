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

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.Getter;
import lombok.Setter;
import org.apache.fineract.infrastructure.core.domain.AbstractAuditableWithUTCDateTimeCustom;

@Entity
@Table(name = "m_loan_balloon_product_configuration")
@Getter
@Setter
public class BalloonProductConfiguration extends AbstractAuditableWithUTCDateTimeCustom<Long> {

    @Column(name = "product_id", nullable = false, unique = true)
    private Long productId;
    @Column(name = "receivable_account_id", nullable = false)
    private Long receivableAccountId;
    @Column(name = "maximum_extension_days", nullable = false)
    private int maximumExtensionDays;
    @Column(name = "enabled", nullable = false)
    private boolean enabled;
    @Version
    private long version;
}
