package org.apache.fineract.portfolio.savings.passbook;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Fixed Spanish amount-in-words rule used because the legacy letter-conversion routine was not recovered.
 */
public final class SpanishCurrencyWords {

    private static final String[] BELOW_TWENTY = { "CERO", "UN", "DOS", "TRES", "CUATRO", "CINCO", "SEIS", "SIETE", "OCHO", "NUEVE", "DIEZ",
            "ONCE", "DOCE", "TRECE", "CATORCE", "QUINCE", "DIECISEIS", "DIECISIETE", "DIECIOCHO", "DIECINUEVE" };
    private static final String[] TENS = { "", "", "VEINTE", "TREINTA", "CUARENTA", "CINCUENTA", "SESENTA", "SETENTA", "OCHENTA", "NOVENTA" };
    private static final String[] HUNDREDS = { "", "CIENTO", "DOSCIENTOS", "TRESCIENTOS", "CUATROCIENTOS", "QUINIENTOS", "SEISCIENTOS",
            "SETECIENTOS", "OCHOCIENTOS", "NOVECIENTOS" };

    private SpanishCurrencyWords() {}

    public static String dollars(final BigDecimal amount) {
        final BigDecimal scaled = amount.abs().setScale(2, RoundingMode.HALF_UP);
        final long dollars = scaled.longValue();
        final int cents = scaled.remainder(BigDecimal.ONE).movePointRight(2).intValue();
        return words(dollars) + String.format(" CON %02d/100 DOLARES", cents);
    }

    static String words(final long value) {
        if (value == 0) {
            return "CERO";
        }
        if (value == 100) {
            return "CIEN";
        }
        if (value < 1000) {
            return belowThousand((int) value);
        }
        if (value < 1_000_000) {
            final long thousands = value / 1000;
            final int remainder = (int) (value % 1000);
            final String head = thousands == 1 ? "MIL" : belowThousand((int) thousands) + " MIL";
            return remainder == 0 ? head : head + " " + belowThousand(remainder);
        }
        final long millions = value / 1_000_000;
        final long remainder = value % 1_000_000;
        final String head = millions == 1 ? "UN MILLON" : words(millions) + " MILLONES";
        return remainder == 0 ? head : head + " " + words(remainder);
    }

    private static String belowThousand(final int value) {
        if (value < 20) {
            return BELOW_TWENTY[value];
        }
        if (value < 30) {
            return value == 20 ? "VEINTE" : "VEINTI" + BELOW_TWENTY[value - 20];
        }
        if (value < 100) {
            final int tens = value / 10;
            final int ones = value % 10;
            return ones == 0 ? TENS[tens] : TENS[tens] + " Y " + BELOW_TWENTY[ones];
        }
        final int hundreds = value / 100;
        final int remainder = value % 100;
        if (value == 100) {
            return "CIEN";
        }
        return remainder == 0 ? HUNDREDS[hundreds] : HUNDREDS[hundreds] + " " + belowThousand(remainder);
    }
}
