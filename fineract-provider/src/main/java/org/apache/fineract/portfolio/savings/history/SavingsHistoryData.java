package org.apache.fineract.portfolio.savings.history;

import java.util.List;
import java.util.Map;

/** Read-only history projection. Monetary values remain decimal strings, never floating-point calculations. */
public final class SavingsHistoryData {

    private SavingsHistoryData() {}

    public record Event(String id, String category, String type, String date, String recordedAt, String actor, String amount,
            String balance, String direction, boolean reversed, boolean reversal, boolean routineAccrual, Long transactionId,
            Long passbookId, Map<String, String> details) {}

    public record Source(String name, String status) {}

    public record Page(Long accountId, Long clientId, String currencyCode, int total, int offset, int limit, List<Event> events,
            List<Source> sources, List<String> coverage) {}

    /** Identifiers are verified persisted relationships; the client owns routing, not the accounting identifier convention. */
    public record Evidence(String kind, String id, String status, Long accountId, Long clientId, Map<String, String> details) {}

    public record Detail(Event event, List<Evidence> evidence, List<Source> sources) {}
}
