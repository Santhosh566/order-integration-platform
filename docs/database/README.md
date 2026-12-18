# Database diagram

The schema of the Order Integration Platform: **47 tables, 58 foreign keys**, PostgreSQL 15 with PostGIS, built by
Flyway (V1–V29). Generated from the live database; `flyway_schema_history` (Flyway) and `spatial_ref_sys`
(PostGIS) are left out.

| File | What it is |
|---|---|
| [`schema.dbml`](schema.dbml) | Every table, column, type, default, primary key, unique key and relation, grouped by area (DBML) |
| This page | The same relations as a Mermaid ER diagram (key columns only) |

## Open it in a diagram tool

| Tool | Open source | How |
|---|---|---|
| **drawDB** (drawdb.app) | yes | *Import from* → **DBML** → paste `schema.dbml` |
| **ChartDB** (chartdb.io) | yes | New diagram → PostgreSQL → **DBML** import (or run its query on the database) |
| **dbdiagram.io** | no (free tier) | Paste `schema.dbml` into the editor |
| **DBeaver** | yes | Connect to `localhost:5434`, database `orders` → right-click `public` → *View Diagram* |
| **pgAdmin 4** | yes | Right-click the database → **ERD For Database** |
| **SchemaSpy** | yes | `docker run --rm --network host -v "$PWD/out:/output" schemaspy/schemaspy -t pgsql11 -host localhost -port 5434 -db orders -u orders -p orders -s public` → open `out/index.html` |

In the diagram tools, the **TableGroups** colour the areas: users, catalogue, warehouses and stock, orders,
checkout and promotions, wallet, delivery and tracking, returns, and Camel's own tables.

## Areas

| Area | Tables | Centre of it |
|---|---|---|
| Users and accounts | `app_users`, `user_roles`, `user_profiles`, `customer_addresses`, `audit_logs` | `app_users.user_id` is the customer id on orders, the driver id on deliveries |
| Catalogue | `inventory`, `categories`, `category_spec_keys`, `product_prices`, `product_images`, `product_specs`, `reviews`, `wishlist_items` | `inventory.sku`; its quantities are the **totals** over all warehouses |
| Warehouses and stock | `warehouses`, `warehouse_stock`, `stock_movements` | stock per `(warehouse_id, sku)`; every change is a `stock_movements` row |
| Orders | `orders`, `order_items`, `order_changes`, `payment_transactions`, `outbox_events`, `customer_notifications`, `dead_letter_events`, `document_sequences` | `orders.order_id`; `orders.warehouse_id` is where it ships from |
| Checkout and promotions | `coupons`, `coupon_targets`, `promotions`, `carts`, `cart_items`, `public_holidays`, `pin_codes` | coupons by `code`; one open cart per customer |
| Wallet and gift cards | `wallets`, `wallet_transactions`, `gift_cards`, `gift_card_attempts` | one wallet per customer; every change in `wallet_transactions` |
| Delivery and tracking | `delivery_assignments`, `delivery_ratings`, `driver_locations`, `driver_location_trail` | one live assignment per order; positions are PostGIS points |
| Returns and credit notes | `return_requests`, `return_items`, `return_pickups`, `credit_notes`, `credit_note_lines` | a credit note per refund, lines per returned unit |
| Camel | `camel_messageprocessed`, `fulfillment_aggregation`, `fulfillment_aggregation_completed` | Camel's idempotent repository and the aggregator's store; no foreign keys |

## Relations (Mermaid)

Arrows read "one `left` has many `right`"; the label is the foreign-key column.

```mermaid
erDiagram
    orders ||--o{ order_items : "order_id"
    coupons ||--o{ orders : "coupon_code"
    app_users ||--o{ orders : "customer_id"
    warehouses ||--o{ orders : "warehouse_id"
    categories ||--o{ inventory : "category_id"
    warehouses ||--o{ app_users : "home_warehouse_id"
    app_users ||--o{ user_roles : "user_id"
    app_users ||--o{ customer_addresses : "user_id"
    app_users ||--o{ delivery_assignments : "delivery_user_id"
    orders ||--o{ delivery_assignments : "order_id"
    orders ||--o{ payment_transactions : "order_id"
    inventory ||--o{ product_prices : "sku"
    inventory ||--o{ stock_movements : "sku"
    warehouses ||--o{ stock_movements : "warehouse_id"
    orders ||--o{ return_requests : "order_id"
    order_items ||--o{ return_items : "order_item_id"
    return_requests ||--o{ return_items : "return_id"
    orders ||--o{ credit_notes : "order_id"
    payment_transactions ||--o{ credit_notes : "payment_id"
    return_requests ||--o{ credit_notes : "return_id"
    credit_notes ||--o{ credit_note_lines : "credit_note_number"
    order_items ||--o{ credit_note_lines : "order_item_id"
    app_users ||--o{ return_pickups : "delivery_user_id"
    return_requests ||--o{ return_pickups : "return_id"
    categories ||--o{ categories : "parent_id"
    inventory ||--o{ product_images : "sku"
    inventory ||--o{ product_specs : "sku"
    categories ||--o{ category_spec_keys : "category_id"
    app_users ||--o{ reviews : "customer_id"
    orders ||--o{ reviews : "order_id"
    inventory ||--o{ reviews : "sku"
    app_users ||--o{ wishlist_items : "customer_id"
    inventory ||--o{ wishlist_items : "sku"
    app_users ||--o{ coupons : "customer_id"
    delivery_assignments ||--o{ delivery_ratings : "assignment_id"
    app_users ||--o{ delivery_ratings : "delivery_user_id"
    orders ||--o{ delivery_ratings : "order_id"
    app_users ||--o{ user_profiles : "user_id"
    categories ||--o{ coupon_targets : "category_id"
    coupons ||--o{ coupon_targets : "coupon_code"
    inventory ||--o{ coupon_targets : "sku"
    categories ||--o{ promotions : "category_id"
    coupons ||--o{ promotions : "coupon_code"
    inventory ||--o{ promotions : "sku"
    app_users ||--o{ wallets : "customer_id"
    wallets ||--o{ wallet_transactions : "customer_id"
    gift_cards ||--o{ wallet_transactions : "gift_card_id"
    orders ||--o{ wallet_transactions : "order_id"
    app_users ||--o{ gift_cards : "redeemed_by"
    orders ||--o{ order_changes : "order_id"
    app_users ||--o{ carts : "customer_id"
    orders ||--o{ carts : "order_id"
    carts ||--o{ cart_items : "cart_id"
    inventory ||--o{ cart_items : "sku"
    app_users ||--o{ driver_locations : "driver_id"
    app_users ||--o{ driver_location_trail : "driver_id"
    inventory ||--o{ warehouse_stock : "sku"
    warehouses ||--o{ warehouse_stock : "warehouse_id"
    app_users {
        varchar user_id PK
        bigint home_warehouse_id FK
    }
    audit_logs {
        bigint id PK
    }
    camel_messageprocessed {
        varchar processorname PK
        varchar messageid PK
    }
    cart_items {
        bigint cart_id PK, FK
        varchar sku PK, FK
    }
    carts {
        bigint cart_id PK
        varchar customer_id FK
        varchar order_id FK
    }
    categories {
        bigint category_id PK
        bigint parent_id FK
    }
    category_spec_keys {
        bigint category_id PK, FK
        varchar name PK
    }
    coupon_targets {
        bigint target_id PK
        varchar coupon_code FK
        varchar sku FK
        bigint category_id FK
    }
    coupons {
        varchar code PK
        varchar customer_id FK
    }
    credit_note_lines {
        bigint id PK
        varchar credit_note_number FK
        bigint order_item_id FK
    }
    credit_notes {
        varchar credit_note_number PK
        varchar order_id FK
        varchar return_id FK
        bigint payment_id FK
    }
    customer_addresses {
        bigint address_id PK
        varchar user_id FK
    }
    customer_notifications {
        varchar id PK
    }
    dead_letter_events {
        bigint id PK
    }
    delivery_assignments {
        bigint assignment_id PK
        varchar order_id FK
        varchar delivery_user_id FK
    }
    delivery_ratings {
        varchar order_id PK, FK
        bigint assignment_id FK
        varchar delivery_user_id FK
    }
    document_sequences {
        varchar series PK
        char financial_year PK
    }
    driver_location_trail {
        bigint point_id PK
        varchar driver_id FK
    }
    driver_locations {
        varchar driver_id PK, FK
    }
    fulfillment_aggregation {
        varchar id PK
    }
    fulfillment_aggregation_completed {
        varchar id PK
    }
    gift_card_attempts {
        bigint attempt_id PK
    }
    gift_cards {
        bigint gift_card_id PK
        varchar redeemed_by FK
    }
    inventory {
        varchar sku PK
        bigint category_id FK
    }
    order_changes {
        bigint change_id PK
        varchar order_id FK
    }
    order_items {
        bigint id PK
        varchar order_id FK
    }
    orders {
        varchar order_id PK
        varchar customer_id FK
        varchar coupon_code FK
        bigint warehouse_id FK
    }
    outbox_events {
        varchar id PK
    }
    payment_transactions {
        bigint payment_id PK
        varchar order_id FK
    }
    pin_codes {
        char pin PK
    }
    product_images {
        bigint image_id PK
        varchar sku FK
    }
    product_prices {
        bigint id PK
        varchar sku FK
    }
    product_specs {
        varchar sku PK, FK
        varchar name PK
    }
    promotions {
        bigint promotion_id PK
        varchar sku FK
        bigint category_id FK
        varchar coupon_code FK
    }
    public_holidays {
        bigint holiday_id PK
    }
    return_items {
        bigint id PK
        varchar return_id FK
        bigint order_item_id FK
    }
    return_pickups {
        bigint pickup_id PK
        varchar return_id FK
        varchar delivery_user_id FK
    }
    return_requests {
        varchar return_id PK
        varchar order_id FK
    }
    reviews {
        bigint review_id PK
        varchar sku FK
        varchar customer_id FK
        varchar order_id FK
    }
    stock_movements {
        bigint id PK
        varchar sku FK
        bigint warehouse_id FK
    }
    user_profiles {
        varchar user_id PK, FK
    }
    user_roles {
        varchar user_id PK, FK
        varchar role PK
    }
    wallet_transactions {
        bigint wallet_txn_id PK
        varchar customer_id FK
        varchar order_id FK
        bigint gift_card_id FK
    }
    wallets {
        varchar customer_id PK, FK
    }
    warehouse_stock {
        bigint warehouse_id PK, FK
        varchar sku PK, FK
    }
    warehouses {
        bigint warehouse_id PK
    }
    wishlist_items {
        varchar customer_id PK, FK
        varchar sku PK, FK
    }
```

## Regenerate

`schema.dbml` and the diagram above describe the schema after V29. After a new migration, update them, or let
SchemaSpy, DBeaver or pgAdmin read the database directly; those are always current.
