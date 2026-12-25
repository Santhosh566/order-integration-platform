---
title: Admin operations
audience: admin
---

# Admin operations

## Approving and rejecting returns

Returns wait in the returns queue. Approving sends a delivery partner to collect the items. Rejecting needs a note for the customer that explains why.

## Inspecting returned items

When returned items reach the hub, record the condition of each item. The refund and its credit note are issued when the inspection is recorded, never before.

## Goodwill refunds and wallet credits

A goodwill refund is for a delivered order and comes with a credit note. An admin can also credit a customer's wallet with a reason; to take money back, debit it from the wallet.

## Failed deliveries

An order whose delivery failed waits at the hub. Any partner can take it again, or an admin can return it to stock and refund it.

## Failed messages (dead letter queue)

Messages that could not be processed are kept in the dead letter queue with the error. After fixing the cause, replay the message to process it again, or dismiss it with a note if it should not be processed.

## Orders above the risk limit

Orders above {{inr:orders.risk.max-order-value}} are rejected by the fraud check. Orders above {{inr:orders.fulfillment.priority-above}} also go to the priority desk.
