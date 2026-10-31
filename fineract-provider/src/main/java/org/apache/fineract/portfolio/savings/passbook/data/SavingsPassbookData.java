package org.apache.fineract.portfolio.savings.passbook.data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public class SavingsPassbookData {

    private final Long id;
    private final Long savingsAccountId;
    private final String accountNo;
    private final String productName;
    private final String passbookNumber;
    private final String status;
    private final LocalDate assignedDate;
    private final Long issuedOfficeId;
    private final Integer nextPageNumber;
    private final Integer nextLineInPage;
    private final String layoutProfileVersion;
    private final Long replacesPassbookId;
    private final String sourcePrintLine;
    private final String sourceStatusRaw;
    private final String sourceTypeRaw;
    private final Integer version;
    private final boolean cursorInitialized;
    private final int unprintedCount;
    private final List<Event> events;
    private final List<Line> lines;

    @Getter
    @RequiredArgsConstructor
    public static class Event {

        private final Long id;
        private final String type;
        private final LocalDate effectiveDate;
        private final String priorStatus;
        private final String newStatus;
        private final Integer priorPageNumber;
        private final Integer newPageNumber;
        private final Integer priorLineInPage;
        private final Integer newLineInPage;
        private final String reasonText;
        private final Long relatedPassbookId;
    }

    @Getter
    @RequiredArgsConstructor
    public static class Line {

        private final Long id;
        private final Long savingsTransactionId;
        private final Integer pageNumber;
        private final Integer lineInPage;
        private final String renderedText;
        private final LocalDate transactionDate;
        private final BigDecimal debit;
        private final BigDecimal credit;
        private final BigDecimal balance;
    }
}
