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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.Setter;
import org.apache.fineract.infrastructure.core.domain.AbstractAuditableWithUTCDateTimeCustom;
import org.apache.fineract.infrastructure.core.serialization.gson.LocalDateAdapter;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;

/** Immutable executed plan and its approval provenance; native schedule/transactions own the unpaid balance. */
@Entity
@Table(name = "m_loan_balloon_operation")
@Getter
@Setter
public class LoanBalloonOperation extends AbstractAuditableWithUTCDateTimeCustom<Long> {

    private static final Gson JSON = new GsonBuilder().registerTypeAdapter(LocalDate.class, new LocalDateAdapter().nullSafe()).create();

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "loan_id", nullable = false)
    private Loan loan;
    @Version
    private long version;
    @Column(name = "status", nullable = false, length = 20)
    private String status = "DRAFT";
    @Column(name = "effective_date", nullable = false)
    private LocalDate effectiveDate;
    @Column(name = "due_date", nullable = false)
    private LocalDate dueDate;
    @Column(name = "name", nullable = false, length = 100)
    private String name;
    @Column(name = "reason", nullable = false, length = 1000)
    private String reason;
    @Column(name = "repayment_source", nullable = false, length = 1000)
    private String repaymentSource;
    @Column(name = "prepared_by", nullable = false)
    private Long preparedBy;
    @Column(name = "validated_by")
    private Long validatedBy;
    @Column(name = "after_transaction_id")
    private Long afterTransactionId;
    @Column(name = "cxcreceivable_account_id", nullable = false)
    private Long receivableAccountId;
    @Column(name = "quote_hash", nullable = false, length = 64)
    private String quoteHash;
    @Column(name = "idempotency_key", unique = true, length = 100)
    private String idempotencyKey;
    @Column(name = "plan_json", nullable = false, columnDefinition = "text")
    private String planJson;
    @Column(name = "review_json", nullable = false, columnDefinition = "text")
    private String reviewJson = "{}";
    @Column(name = "reversal_reason", length = 1000)
    private String reversalReason;

    @Column(name = "charge_portions_json", nullable = false, columnDefinition = "text")
    private String chargePortionsJson = "[]";
    @Column(name = "source_accounts_json", nullable = false, columnDefinition = "text")
    private String sourceAccountsJson = "{}";

    public List<BalloonChargeHandling.Portion> chargePortions() {
        return JSON.fromJson(chargePortionsJson, new TypeToken<List<BalloonChargeHandling.Portion>>() {}.getType());
    }

    public void setChargePortions(List<BalloonChargeHandling.Portion> portions) {
        chargePortionsJson = JSON.toJson(portions);
    }

    public Map<String, Long> sourceAccounts() {
        return JSON.fromJson(sourceAccountsJson, new TypeToken<Map<String, Long>>() {}.getType());
    }

    public void setSourceAccounts(Map<String, Long> accounts) {
        sourceAccountsJson = JSON.toJson(accounts);
    }

    @Column(name = "before_maturity")
    private LocalDate beforeMaturity;
    @Column(name = "journal_transaction_id", length = 50)
    private String journalTransactionId;

    public BalloonScheduleTransformation.Plan plan() {
        return JSON.fromJson(planJson, BalloonScheduleTransformation.Plan.class);
    }

    public void setPlan(BalloonScheduleTransformation.Plan plan) {
        this.planJson = JSON.toJson(plan);
        this.effectiveDate = plan.effectiveDate();
        this.dueDate = plan.dueDate();
    }

    public boolean isExecuted() {
        return "EXECUTED".equals(status);
    }
}
