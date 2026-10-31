package org.apache.fineract.portfolio.savings.passbook;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.apache.commons.lang3.StringUtils;

/**
 * Candidate 15 transaction-line assembly. Amounts that do not fit are rejected instead of truncated.
 */
public final class Candidate15PassbookLayout {

    public static final String PROFILE = "candidate15";
    public static final int LINES_PER_PAGE = 20;
    public static final int HEADER_BLANK_ROWS = 5;

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    private Candidate15PassbookLayout() {}

    public static String renderLine(final LocalDate date, final String abbreviation, final boolean withdrawal, final BigDecimal amount,
            final BigDecimal balance) {
        if (date == null || amount == null || balance == null || StringUtils.isBlank(abbreviation)) {
            throw new PassbookPrintRejectedException("A passbook line requires a date, abbreviation, amount, and balance.");
        }
        final String paddedAbbreviation = left(abbreviation.trim() + " ", 5);
        final String prefix = " " + DATE.format(date) + " " + paddedAbbreviation + " ";
        final String formattedAmount = money(amount, "###,###.00");
        final String formattedBalance = money(balance, "###,###,###.00");
        final String balanceField = "$  " + rightFit(formattedBalance, 13);
        if (withdrawal) {
            return prefix + "$  " + rightFit(formattedAmount, 12) + " " + "       " + balanceField;
        }
        return prefix + "        " + "$ " + rightFit(formattedAmount, 13) + balanceField;
    }

    public static String abbreviationFor(final int transactionTypeId, final boolean reversal) {
        if (reversal) {
            return "REV";
        }
        return switch (transactionTypeId) {
            case 1 -> "DEP";
            case 2 -> "RET";
            case 3 -> "INT";
            case 18 -> "ISR";
            default -> null;
        };
    }

    public static boolean isWithdrawalFormat(final int transactionTypeId, final boolean reversal) {
        return !reversal && transactionTypeId == 2;
    }

    public static int streamRow(final int lineInPage) {
        return HEADER_BLANK_ROWS + lineInPage;
    }

    public static int[] advance(final int page, final int line, final int printedCount) {
        final int cursor = line + printedCount;
        if (cursor > LINES_PER_PAGE) {
            return new int[] { page + 1, 1 };
        }
        return new int[] { page, cursor };
    }

    private static String money(final BigDecimal value, final String pattern) {
        final DecimalFormat format = new DecimalFormat(pattern, DecimalFormatSymbols.getInstance(Locale.US));
        format.setRoundingMode(RoundingMode.HALF_UP);
        return format.format(value);
    }

    private static String left(final String value, final int width) {
        return value.length() <= width ? value : value.substring(0, width);
    }

    private static String rightFit(final String value, final int width) {
        if (value.length() > width) {
            throw new PassbookPrintRejectedException("Amount " + value + " does not fit in " + width + " characters.");
        }
        return " ".repeat(width - value.length()) + value;
    }

    public static final class PassbookPrintRejectedException extends RuntimeException {

        public PassbookPrintRejectedException(final String message) {
            super(message);
        }
    }
}
