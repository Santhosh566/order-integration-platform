package com.example.orders.ai.tools;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * A change the assistant suggests and the customer may confirm. The assistant never makes it: the web app
 * shows a Confirm button that sends {@code confirm} to the existing endpoint, which checks everything again
 * (ownership, status, quantities, the order version in If-Match). A forged or stale proposal is refused there.
 *
 * @param amount     credit for the cancelled items, or null (a whole order, or a return, refunded after inspection)
 * @param refunded   the amount goes back as money; false for cash on delivery not yet paid (less to pay at the door)
 * @param wholeOrder cancelling these items leaves nothing to deliver, so the order is cancelled
 */
public record Proposal(String id, Kind kind, String orderId, List<Line> items, String reason, BigDecimal amount,
                       String currency, boolean refunded, boolean wholeOrder, String summary, Confirm confirm) {

    public enum Kind { CANCEL_ITEMS, RETURN }

    public record Line(String sku, String name, int quantity) {}

    /** The request the Confirm button sends. */
    public record Confirm(String method, String path, Map<String, String> headers, Object body) {}
}
