package org.apache.fineract.portfolio.savings.passbook;

import java.math.BigDecimal;

/**
 * Visibility and previous-balance rules for the candidate 15 receipt and certification.
 */
public final class SavingsMovementSlipRules {

    private SavingsMovementSlipRules() {}

    public static BigDecimal previousBalance(final boolean credit, final BigDecimal running, final BigDecimal amount) {
        return credit ? running.subtract(amount) : running.add(amount);
    }

    public static String receiptRole(final boolean withdrawal, final boolean partyPresent, final boolean accountOwner) {
        if (!withdrawal || !partyPresent) {
            return null;
        }
        return accountOwner ? "Titular" : "Beneficiario";
    }

    public static boolean showReceiptExtraPerson(final boolean withdrawal, final boolean partyPresent, final boolean accountOwner) {
        return withdrawal && partyPresent && !accountOwner;
    }

    public static boolean showCertificationPerson(final boolean withdrawal) {
        return withdrawal;
    }
}
