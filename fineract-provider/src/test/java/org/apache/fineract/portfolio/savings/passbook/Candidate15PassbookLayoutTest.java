package org.apache.fineract.portfolio.savings.passbook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.apache.fineract.portfolio.savings.passbook.Candidate15PassbookLayout.PassbookPrintRejectedException;
import org.junit.jupiter.api.Test;

class Candidate15PassbookLayoutTest {

    private static final LocalDate DATE = LocalDate.of(2026, 3, 4);

    @Test
    void keepsTheLegacyAbbreviationShift() {
        final String shortLine = Candidate15PassbookLayout.renderLine(DATE, "D", false, new BigDecimal("10.00"), new BigDecimal("10.00"));
        final String fullLine = Candidate15PassbookLayout.renderLine(DATE, "ABCDE", false, new BigDecimal("10.00"), new BigDecimal("10.00"));
        assertTrue(shortLine.contains(" D "));
        assertFalse(shortLine.contains("ABCDE"));
        assertTrue(fullLine.contains(" ABCDE "));
        assertTrue(shortLine.indexOf("$") < fullLine.indexOf("$") || shortLine.length() != fullLine.length());
    }

    @Test
    void lineOneIsStreamRowSixAfterFiveHeaderBlanks() {
        assertEquals(5, Candidate15PassbookLayout.HEADER_BLANK_ROWS);
        assertEquals(6, Candidate15PassbookLayout.streamRow(1));
        final String line = Candidate15PassbookLayout.renderLine(DATE, "DEP", false, new BigDecimal("25.50"), new BigDecimal("100.00"));
        assertFalse(line.startsWith("\n"));
        assertTrue(line.startsWith(" 04/03/2026 DEP "));
    }

    @Test
    void rejectsAnAmountThatDoesNotFit() {
        assertThrows(PassbookPrintRejectedException.class, () -> Candidate15PassbookLayout.renderLine(DATE, "RET", true,
                new BigDecimal("10000000.00"), new BigDecimal("1.00")));
    }

    @Test
    void keepsANegativeBalanceSignUntilItOverflows() {
        final String line = Candidate15PassbookLayout.renderLine(DATE, "RET", true, new BigDecimal("5.00"), new BigDecimal("-5.00"));
        assertTrue(line.contains("-5.00"));
        assertThrows(PassbookPrintRejectedException.class, () -> Candidate15PassbookLayout.renderLine(DATE, "DEP", false,
                new BigDecimal("1.00"), new BigDecimal("-100000000000.00")));
    }

    @Test
    void lineTwentyAdvancesToTheNextPageWithoutMarkingTheBookFull() {
        final int[] next = Candidate15PassbookLayout.advance(3, 20, 1);
        assertEquals(4, next[0]);
        assertEquals(1, next[1]);
    }

    @Test
    void wordsAndPreviousBalanceFollowTheSlipRules() {
        assertEquals("CERO CON 00/100 DOLARES", SpanishCurrencyWords.dollars(new BigDecimal("0.00")));
        assertEquals("UN CON 50/100 DOLARES", SpanishCurrencyWords.dollars(new BigDecimal("1.50")));
        assertEquals("VEINTIUN CON 00/100 DOLARES", SpanishCurrencyWords.dollars(new BigDecimal("21")));
        assertEquals("CIEN CON 00/100 DOLARES", SpanishCurrencyWords.dollars(new BigDecimal("100")));
        assertEquals(new BigDecimal("80.00"),
                SavingsMovementSlipRules.previousBalance(true, new BigDecimal("100.00"), new BigDecimal("20.00")));
        assertEquals(new BigDecimal("120.00"),
                SavingsMovementSlipRules.previousBalance(false, new BigDecimal("100.00"), new BigDecimal("20.00")));
        assertEquals("Titular", SavingsMovementSlipRules.receiptRole(true, true, true));
        assertFalse(SavingsMovementSlipRules.showReceiptExtraPerson(true, true, true));
        assertEquals("Beneficiario", SavingsMovementSlipRules.receiptRole(true, true, false));
        assertTrue(SavingsMovementSlipRules.showReceiptExtraPerson(true, true, false));
        assertNull(SavingsMovementSlipRules.receiptRole(false, true, true));
        assertTrue(SavingsMovementSlipRules.showCertificationPerson(true));
        assertFalse(SavingsMovementSlipRules.showCertificationPerson(false));
    }
}
