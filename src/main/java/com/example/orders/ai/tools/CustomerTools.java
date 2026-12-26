package com.example.orders.ai.tools;

import com.example.orders.ai.config.AiProperties;
import com.example.orders.ai.rag.PolicyAssistant;
import com.example.orders.delivery.LiveTrackingService;
import com.example.orders.exception.OrderNotFoundException;
import com.example.orders.model.Order;
import com.example.orders.model.OrderItem;
import com.example.orders.model.OrderStatus;
import com.example.orders.model.ReturnRequest;
import com.example.orders.security.CurrentUser;
import com.example.orders.security.Viewer;
import com.example.orders.service.OrderAccessService;
import com.example.orders.service.PartialCancelService;
import com.example.orders.service.ReturnService;
import com.example.orders.service.WalletService;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.document.Document;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What the support assistant can look up for the customer who is chatting, and the two changes it can propose.
 *
 * Rules every tool follows (docs/SPRING_AI_PLAN.txt, security checklist):
 * - who is asking comes from the login token (SecuredToolCallback puts it on the thread), never from the model:
 *   no tool takes a customer id, and an order of someone else answers exactly like a missing one;
 * - every tool goes through the service the REST API uses, with the same ownership checks;
 * - nothing here changes an order, money or stock. The propose tools only check that a change is possible and
 *   hand a Proposal to the web app, where the customer confirms it through the existing endpoint.
 *
 * Results are small records: the model reads them, so they carry what an answer needs and nothing more.
 */
@Component
@Transactional(readOnly = true)
public class CustomerTools {

    public record OrderSummary(String orderId, LocalDateTime placedAt, OrderStatus status, BigDecimal total,
                               String currency) {}

    public record ItemLine(String sku, String name, int ordered, int cancelled, BigDecimal unitPrice) {}

    public record OrderDetails(String orderId, LocalDateTime placedAt, OrderStatus status, LocalDateTime statusSince,
                               String paymentMethod, BigDecimal total, BigDecimal cancelledTotal, BigDecimal refundedTotal,
                               BigDecimal amountDueAtDoor, String currency, LocalDate deliveryDate, String deliveryWindow,
                               LocalDateTime deliveredAt, String city, String pinCode, String couponCode,
                               String invoiceNumber, List<ItemLine> items) {}

    public record TrackingInfo(String orderId, OrderStatus status, boolean liveMap, String message, String driverFirstName,
                               Double distanceKm, Integer etaMinutes, LocalDateTime etaAt, boolean driverInYourArea,
                               String carrier, String trackingNumber) {}

    public record WalletEntry(String kind, BigDecimal amount, LocalDateTime at, String orderId) {}

    public record WalletInfo(BigDecimal balance, BigDecimal available, String currency, List<WalletEntry> recent) {}

    public record ReturnInfo(String returnId, String orderId, ReturnRequest.Status status, LocalDateTime requestedAt,
                             String decisionNote, String pickupStatus, List<Map<String, Object>> items) {}

    public record PolicyPassage(String title, String section, String file, String text) {}

    /** One item the customer wants to cancel or return. */
    public record ChangeLine(@ToolParam(description = "The product SKU, as listed in the order details") String sku,
                             @ToolParam(description = "How many units") int quantity) {}

    private final OrderAccessService orderAccess;
    private final LiveTrackingService tracking;
    private final WalletService wallets;
    private final ReturnService returns;
    private final PartialCancelService partialCancel;
    private final VectorStore vectorStore;
    private final AiProperties properties;
    private final CurrentUser currentUser;
    private final JdbcTemplate jdbc;

    public CustomerTools(OrderAccessService orderAccess, LiveTrackingService tracking, WalletService wallets,
                         ReturnService returns, PartialCancelService partialCancel, VectorStore vectorStore,
                         AiProperties properties, CurrentUser currentUser, JdbcTemplate jdbc) {
        this.orderAccess = orderAccess;
        this.tracking = tracking;
        this.wallets = wallets;
        this.returns = returns;
        this.partialCancel = partialCancel;
        this.vectorStore = vectorStore;
        this.properties = properties;
        this.currentUser = currentUser;
        this.jdbc = jdbc;
    }

    /** The tools for a ChatClient, each one run as the caller (SecuredToolCallback). */
    public ToolCallback[] callbacks() {
        return Arrays.stream(MethodToolCallbackProvider.builder().toolObjects(this).build().getToolCallbacks())
                .map(SecuredToolCallback::new)
                .toArray(ToolCallback[]::new);
    }

    // ---- Look-ups ----

    @Tool(description = "The customer's most recent orders, newest first: order id, when it was placed, status and total. "
            + "Use it when the customer does not give an order id, or says 'my last order'.")
    public List<OrderSummary> listMyOrders(
            @ToolParam(description = "How many orders to list, 1 to 10", required = false) Integer limit) {
        int n = limit == null ? 5 : Math.max(1, Math.min(10, limit));
        // Always the caller's own orders, admins included: this is the customer's chat
        return jdbc.query("select order_id, created_at, status, total, currency from orders "
                        + "where customer_id = ? and deleted_at is null order by created_at desc limit ?",
                (rs, i) -> new OrderSummary(rs.getString("order_id"), rs.getObject("created_at", LocalDateTime.class),
                        OrderStatus.valueOf(rs.getString("status")), rs.getBigDecimal("total"), rs.getString("currency")),
                viewer().userId(), n);
    }

    @Tool(description = "Details of one of the customer's orders: status, items with SKUs, payment method, amounts, "
            + "delivery date and slot. Needed before proposing a cancellation or a return, for the SKUs.")
    public OrderDetails getOrderDetails(@ToolParam(description = "The order id, like ORD-...") String orderId) {
        Order o = visible(orderId);
        List<ItemLine> items = o.getItems().stream()
                .map(l -> new ItemLine(l.getSku(), l.getProductName(), l.getQuantity(), l.getCancelledQuantity(), l.getPrice()))
                .toList();
        return new OrderDetails(o.getOrderId(), o.getCreatedAt(), o.getStatus(), o.getStatusChangedAt(),
                o.isCashOnDelivery() ? "Cash on delivery" : "Prepaid", o.getTotal(), o.getCancelledTotal(),
                o.getRefundedTotal(), o.isCashOnDelivery() ? o.amountDue() : null, o.getCurrency(), o.getDeliveryDate(),
                o.getDeliveryWindow() == null ? null : o.getDeliveryWindow().name(), o.getDeliveredAt(),
                o.getShippingAddress() == null ? null : o.getShippingAddress().getCity(),
                o.getShippingAddress() == null ? null : o.getShippingAddress().getPostalCode(),
                o.getCouponCode(), o.getInvoiceNumber(), items);
    }

    @Tool(description = "Where an order is now: its status, and when it is out for delivery with our driver, the driver's "
            + "first name, distance and estimated arrival. For courier deliveries, the carrier and tracking number.")
    public TrackingInfo trackOrder(@ToolParam(description = "The order id") String orderId) {
        Order o = visible(orderId);
        LiveTrackingService.Tracking t = tracking.tracking(orderId);
        return new TrackingInfo(orderId, t.status(), t.live(), t.message(), t.driverName(), t.distanceKm(), t.etaMinutes(),
                t.etaAt(), t.inYourArea(), o.getCarrier(), o.getTrackingNumber());
    }

    @Tool(description = "The customer's wallet: balance, what new orders can use, and the last five movements "
            + "(refunds, gift cards, payments).")
    public WalletInfo getWalletBalance() {
        WalletService.Wallet w = wallets.wallet(viewer().userId(), 5);
        return new WalletInfo(w.balance(), w.available(), w.currency(), w.history().stream()
                .map(e -> new WalletEntry(e.kind().name(), e.amount(), e.createdAt(), e.orderId()))
                .toList());
    }

    @Tool(description = "Whether a delivered order can still be returned, until when, and how many units of each item. "
            + "Use it before proposing a return.")
    public ReturnService.Eligibility checkReturnEligibility(@ToolParam(description = "The order id") String orderId) {
        return returns.eligibility(orderId);
    }

    @Tool(description = "The customer's return requests, newest first, with their status (REQUESTED, APPROVED, "
            + "PICKED_UP, REJECTED, REFUNDED) and pickup status.")
    public List<ReturnInfo> listMyReturns() {
        return returns.visibleReturns().stream().limit(10)
                .map(r -> new ReturnInfo(r.getReturnId(), r.getOrderId(), r.getStatus(), r.getRequestedAt(),
                        r.getDecisionNote(), r.getPickupStatus(), r.getItems().stream()
                                .map(i -> Map.<String, Object>of("sku", i.getSku(), "quantity", i.getQuantity()))
                                .toList()))
                .toList();
    }

    @Tool(description = "Searches the shop's policy documents (returns, refunds, payments, cash on delivery, delivery "
            + "slots, cancellations, coupons, wallet, gift cards, invoices). Pass the question in English. "
            + "Answer policy questions only from what this returns.")
    public List<PolicyPassage> searchPolicies(@ToolParam(description = "The question, in English") String question) {
        AiProperties.Policies p = properties.policies();
        List<Document> found = vectorStore.similaritySearch(SearchRequest.builder()
                .query(question == null || question.isBlank() ? "shop policy" : question)
                .topK(p.topK())
                .similarityThreshold(p.similarityThreshold())
                .filterExpression(PolicyAssistant.searchFilter(viewer()))
                .build());
        return found.stream().map(d -> new PolicyPassage(String.valueOf(d.getMetadata().get("title")),
                String.valueOf(d.getMetadata().get("section")), String.valueOf(d.getMetadata().get("file")), d.getText()))
                .toList();
    }

    // ---- Proposals: checked, never carried out ----

    @Tool(description = "Proposes cancelling some items of an order that has not left the warehouse yet. Nothing is "
            + "cancelled: the customer sees a Confirm button. Tell them to press it if they agree. Get the SKUs from "
            + "getOrderDetails first.")
    public Map<String, Object> proposeItemCancellation(
            @ToolParam(description = "The order id") String orderId,
            @ToolParam(description = "The items and units to cancel") List<ChangeLine> items,
            @ToolParam(description = "The customer's reason, in their words", required = false) String reason,
            ToolContext toolContext) {
        PartialCancelService.CancelItems request = new PartialCancelService.CancelItems(
                items == null ? List.of() : items.stream().map(i -> new PartialCancelService.CancelLine(i.sku(), i.quantity())).toList(),
                reason);
        PartialCancelService.Preview preview = partialCancel.preview(orderId, request);
        List<Proposal.Line> lines = preview.lines().stream()
                .map(l -> new Proposal.Line(l.sku(), l.name(), l.units())).toList();
        String summary = preview.wholeOrder()
                ? "Cancel the whole order " + orderId + " (nothing else would be left to deliver); every payment is refunded."
                : "Cancel " + describe(lines) + " from order " + orderId + "; "
                        + (preview.refunded() ? "the credit is refunded." : "you pay less at the door.");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", request.items());
        body.put("reason", reason);
        Proposal proposal = new Proposal(UUID.randomUUID().toString(), Proposal.Kind.CANCEL_ITEMS, orderId, lines, reason,
                preview.credit(), preview.currency(), preview.refunded(), preview.wholeOrder(), summary,
                new Proposal.Confirm("POST", "/api/orders/" + orderId + "/cancel-items",
                        Map.of("If-Match", "\"" + preview.orderVersion() + "\""), body));
        ToolCallScope.from(toolContext).proposals().add(proposal);
        return proposed(proposal);
    }

    @Tool(description = "Proposes returning items of a delivered order within the return window. Nothing is requested "
            + "yet: the customer sees a Confirm button. Tell them to press it if they agree. Check eligibility first.")
    public Map<String, Object> proposeReturn(
            @ToolParam(description = "The order id") String orderId,
            @ToolParam(description = "The items and units to return") List<ChangeLine> items,
            @ToolParam(description = "Why the customer is returning them, in their words") String reason,
            ToolContext toolContext) {
        ReturnService.NewReturn request = new ReturnService.NewReturn(orderId, reason,
                items == null ? List.of() : items.stream().map(i -> new ReturnService.ReturnLine(i.sku(), i.quantity())).toList());
        List<Proposal.Line> lines = returns.preview(request).stream()
                .map(r -> new Proposal.Line(r.sku(), r.name(), r.units())).toList();
        String currency = visible(orderId).getCurrency();
        Proposal proposal = new Proposal(UUID.randomUUID().toString(), Proposal.Kind.RETURN, orderId, lines, reason,
                null, currency, true, false,
                "Return " + describe(lines) + " from order " + orderId + "; refunded after the pickup and inspection.",
                new Proposal.Confirm("POST", "/api/returns", Map.of(), request));
        ToolCallScope.from(toolContext).proposals().add(proposal);
        return proposed(proposal);
    }

    // ---- helpers ----

    private Viewer viewer() {
        return currentUser.require();
    }

    private Order visible(String orderId) {
        Order order = orderId == null ? null : orderAccess.findVisible(orderId.trim());
        if (order == null) {
            throw new OrderNotFoundException(orderId);
        }
        return order;
    }

    private static String describe(List<Proposal.Line> lines) {
        return String.join(", ", lines.stream().map(l -> l.quantity() + " × " + (l.name() != null ? l.name() : l.sku())).toList());
    }

    /** What the model hears: the proposal is shown, nothing has happened yet. */
    private static Map<String, Object> proposed(Proposal proposal) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("proposalId", proposal.id());
        result.put("shownToCustomer", true);
        result.put("done", false);
        result.put("summary", proposal.summary());
        result.put("amount", proposal.amount());
        result.put("note", "Nothing has been changed. The customer must press Confirm in the chat to do it.");
        return result;
    }
}
