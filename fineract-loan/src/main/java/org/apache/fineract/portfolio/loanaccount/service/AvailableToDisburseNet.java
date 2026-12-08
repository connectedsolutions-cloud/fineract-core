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
package org.apache.fineract.portfolio.loanaccount.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.portfolio.loanaccount.data.ChargeTaxResult;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanCharge;
import org.apache.fineract.portfolio.loanaccount.domain.RefinancingOriginationContext;
import org.apache.fineract.portfolio.tax.domain.TaxGroupMappings;
import org.apache.fineract.portfolio.tax.service.TaxUtils;

/**
 * Fee plus tax withheld from the amount delivered for charge time {@code AVAILABLE_AT_CASHIER}. This class has no
 * collaborators, so the disbursal template can use it without depending on {@link LoanChargeService}.
 */
public class AvailableToDisburseNet {

    /**
     * Committee-prepared cash loans already withheld these charges, and refinance origination already includes them in
     * {@link LoanChargeService#deriveSumTotalChargesDueAtDisbursementForNetDisbursal}.
     */
    public BigDecimal derive(final Loan loan, final LocalDate date) {
        if (loan.isProgressiveSchedule() || loan.isComitePreProcessed() || RefinancingOriginationContext.applies(loan.getId())) {
            return BigDecimal.ZERO;
        }
        BigDecimal total = BigDecimal.ZERO;
        for (final LoanCharge loanCharge : loan.getActiveCharges()) {
            if (loanCharge.isWaived() || loanCharge.isFullyPaid() || loanCharge.getChargeTimeType() == null
                    || !loanCharge.getChargeTimeType().isAvailableAtCashier()) {
                continue;
            }
            final ChargeTaxResult result = chargeTax(loan, loanCharge, date);
            total = total.add(result.getChargeBaseAmount()).add(result.getTaxAmount());
        }
        return total;
    }

    public BigDecimal netAfter(final BigDecimal net, final Loan loan, final LocalDate date) {
        if (net == null) {
            return null;
        }
        final BigDecimal adjusted = net.subtract(derive(loan, date));
        return adjusted.signum() < 0 ? BigDecimal.ZERO : adjusted;
    }

    /**
     * Tax for a loan charge: total = chargeBaseAmount * (chargePercentAmount / 100), where chargePercentAmount is the
     * sum of applicable tax percentages from the charge's tax group.
     */
    public ChargeTaxResult chargeTax(final Loan loan, final LoanCharge loanCharge, final LocalDate date) {
        final BigDecimal chargeBaseAmount = loanCharge.amount();
        if (chargeBaseAmount == null || chargeBaseAmount.compareTo(BigDecimal.ZERO) <= 0) {
            return ChargeTaxResult.zero();
        }
        final var charge = loanCharge.getCharge();
        var taxGroup = charge != null ? charge.getTaxGroup() : null;
        if (taxGroup == null || taxGroup.getTaxGroupMappings() == null || taxGroup.getTaxGroupMappings().isEmpty()) {
            return ChargeTaxResult.noTax(chargeBaseAmount);
        }
        final int scale = loan.getCurrency().getDigitsAfterDecimal();
        double chargePercentAmount = 0;
        for (TaxGroupMappings mapping : taxGroup.getTaxGroupMappings()) {
            if (mapping.occursOnDayFromAndUpToAndIncluding(date)) {
                var percentage = mapping.getTaxComponent().getApplicablePercentage(date);
                if (percentage != null) {
                    chargePercentAmount += percentage.doubleValue();
                }
            }
        }
        double totalValue = chargeBaseAmount.doubleValue() * (chargePercentAmount / 100.0);
        BigDecimal total = BigDecimal.valueOf(totalValue).setScale(scale, MoneyHelper.getRoundingMode());
        var taxSplit = TaxUtils.splitTax(chargeBaseAmount, date, taxGroup.getTaxGroupMappings(), scale);
        return new ChargeTaxResult(chargeBaseAmount, total, total, taxSplit);
    }
}
