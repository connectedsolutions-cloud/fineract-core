package org.apache.fineract.portfolio.savings.passbook.data;

import java.math.BigDecimal;
import java.util.List;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public class PassbookPrintPlanData {

    private final int headerBlankRows;
    private final Integer pageNumber;
    private final Integer startLine;
    private final Integer nextPageNumber;
    private final Integer nextLineInPage;
    private final String layoutProfileVersion;
    private final Integer version;
    private final boolean cursorInitialized;
    private final List<Row> lines;

    @Getter
    @RequiredArgsConstructor
    public static class Row {

        private final Long transactionId;
        private final Integer pageNumber;
        private final Integer lineInPage;
        private final String renderedText;
        private final BigDecimal debit;
        private final BigDecimal credit;
        private final BigDecimal balance;
        private final boolean reversal;
    }
}
