package org.apache.fineract.portfolio.savings.passbook;

public enum SavingsPassbookEventType {

    IMPORT(1),
    ISSUE(2),
    PRINT(3),
    MARK_FULL(4),
    REPLACE(5),
    MARK_LOST(6),
    MARK_DAMAGED(7),
    DEACTIVATE(8),
    CANCEL_ON_ACCOUNT_CLOSE(9),
    CORRECT_CURSOR(10);

    private final int value;

    SavingsPassbookEventType(final int value) {
        this.value = value;
    }

    public int getValue() {
        return this.value;
    }

    public static SavingsPassbookEventType fromInt(final Integer value) {
        for (final SavingsPassbookEventType type : values()) {
            if (type.value == value) {
                return type;
            }
        }
        throw new IllegalArgumentException("Unknown passbook event " + value);
    }
}
