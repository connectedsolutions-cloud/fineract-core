package org.apache.fineract.portfolio.savings.passbook;

public enum SavingsPassbookStatus {

    MIGRATED_UNKNOWN(0),
    ACTIVE(100),
    INACTIVE(200),
    FULL(300),
    REPLACED(400),
    LOST(500),
    DAMAGED(600),
    CANCELLED(700);

    private final int value;

    SavingsPassbookStatus(final int value) {
        this.value = value;
    }

    public int getValue() {
        return this.value;
    }

    public boolean isTerminal() {
        return this != ACTIVE && this != MIGRATED_UNKNOWN;
    }

    public static SavingsPassbookStatus fromInt(final Integer value) {
        if (value == null) {
            return null;
        }
        for (final SavingsPassbookStatus status : values()) {
            if (status.value == value) {
                return status;
            }
        }
        throw new IllegalArgumentException("Unknown passbook status " + value);
    }
}
