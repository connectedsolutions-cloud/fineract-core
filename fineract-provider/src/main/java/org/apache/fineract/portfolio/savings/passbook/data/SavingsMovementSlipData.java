package org.apache.fineract.portfolio.savings.passbook.data;

import java.math.BigDecimal;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public class SavingsMovementSlipData {

    private final Long transactionId;
    private final String accountNo;
    private final String holderName;
    private final String productName;
    private final String officeName;
    private final String submittedByUsername;
    private final String transactionDate;
    private final String generatedAt;
    private final BigDecimal amount;
    private final String amountInWords;
    private final BigDecimal previousBalance;
    private final BigDecimal finalBalance;
    private final String receiptNumber;
    private final String checkNumber;
    private final String paymentTypeName;
    private final String note;
    private final boolean withdrawal;
    private final boolean accountOwner;
    private final String withdrawnByName;
    private final String withdrawnByIdentification;
    private final BigDecimal cashAmount;
    private final BigDecimal chequeAmount;
    private final String transactionLabel;
    private final String personRoleLabel;
    private final boolean showExtraPerson;
    private final boolean showCertificationPerson;
}
