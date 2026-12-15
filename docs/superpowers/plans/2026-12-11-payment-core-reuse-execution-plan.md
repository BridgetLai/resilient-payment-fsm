# Payment Core Reuse — Execution Plan and Appendix

> **Decision owner:** read [`2026-12-11-payment-core-reuse-decisions.md`](2026-12-11-payment-core-reuse-decisions.md) first. The formal design spec is [`../specs/2026-12-13-multi-terminal-order-design.md`](../specs/2026-12-13-multi-terminal-order-design.md). This document contains the SQL, migration runbook, and task-level TDD detail that both documents link to.
>
> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make the payment core usable by POS, web, and H5 clients without inheriting POS-only store/terminal/basket and local-inventory assumptions, while keeping SKU order lines and partial-refund behaviour intact.

**Architecture:** Keep the existing table-driven FSM, five-layer pipeline, CAS, outbox, and channel SPI. Add an explicit `terminalType`, make the retail context optional for non-POS terminals, separate the platform tenant (`merchant_id`) from the acquiring-channel merchant (`channel_merchant_id`), scope the basket guard by tenant/store, make inventory an optional port, and add optional line items to the gateway initiation contract.

**Tech Stack:** Java 21, Spring Boot 3.3.5, MySQL 8.0, Redis 7, Spring Data JPA, Flyway, JUnit 5, Mockito, AssertJ, Testcontainers.

**Spec:** [`docs/superpowers/specs/2026-12-13-multi-terminal-order-design.md`](../specs/2026-12-13-multi-terminal-order-design.md) is the design spec. The [decision summary](2026-12-11-payment-core-reuse-decisions.md) is the one-page decision view. This document is the execution plan and appendix for that spec, and also builds on `docs/spec.md`, `docs/state-machine.md`, and `docs/invariants.md`.

## Reading legend

- 🔴 **MUST READ** — summarised in the decision document; the decision owner must review it before approving Phase 1.
- ⚪ **DETAIL** — implementation reference for the engineer or reviewer. Skip unless you are executing or reviewing the code.

## Contents

- [Reading legend](#reading-legend)
- [Global Constraints](#global-constraints)
- [Review Focus](#review-focus)
- [1. Context and decision](#1-context-and-decision)
- [2. Roadmap and priority](#2-roadmap-and-priority)
  - [2.1 Priority table](#21-priority-table)
  - [2.2 Execution order and gates](#22-execution-order-and-gates)
- [3. Target design for P0-1 and P0-2](#3-target-design-for-p0-1-and-p0-2)
  - [3.1 Identifiers and ownership](#31-identifiers-and-ownership)
  - [3.2 Terminal context and order lines](#32-terminal-context-and-order-lines)
  - [3.3 Inventory as a port](#33-inventory-as-a-port)
  - [3.4 Gateway line items](#34-gateway-line-items)
  - [3.5 API compatibility strategy](#35-api-compatibility-strategy)
- [4. Schema changes (Flyway V3)](#4-schema-changes-flyway-v3)
  - [4.1 V3 migration](#41-v3-migration)
  - [4.2 Entity and snapshot changes](#42-entity-and-snapshot-changes)
  - [4.3 Backfill verification queries](#43-backfill-verification-queries)
- [5. Migration runbook](#5-migration-runbook)
  - [5.1 Pre-flight](#51-pre-flight)
  - [5.2 Apply](#52-apply)
  - [5.3 Smoke checks](#53-smoke-checks)
  - [5.4 Rollback](#54-rollback)
  - [5.5 Production expand/contract appendix](#55-production-expandcontract-appendix)
- [6. Implementation plan](#6-implementation-plan)
  - [Task 1: V3 schema, terminal type, order line mode, and persistence fields](#task-1-v3-schema-terminal-type-order-line-mode-and-persistence-fields)
  - [Task 2: Separate tenant merchant from acquiring merchant](#task-2-separate-tenant-merchant-from-acquiring-merchant)
  - [Task 3: Accept POS, web, H5, and API terminal context](#task-3-accept-pos-web-h5-and-api-terminal-context)
  - [Task 3A: Add amount-only orders for web/H5/API](#task-3a-add-amount-only-orders-for-webh5api)
  - [Task 4: Scope the active basket guard and duplicate detection](#task-4-scope-the-active-basket-guard-and-duplicate-detection)
  - [Task 5: Make inventory an optional port](#task-5-make-inventory-an-optional-port)
  - [Task 6: Add optional SKU line items to gateway initiation](#task-6-add-optional-sku-line-items-to-gateway-initiation)
  - [Task 7: Update API docs and run full verification](#task-7-update-api-docs-and-run-full-verification)
- [7. Acceptance criteria](#7-acceptance-criteria)
- [8. Risks and mitigations](#8-risks-and-mitigations)
- [9. Out of scope for this plan](#9-out-of-scope-for-this-plan)

## Global Constraints

- Java 21, Spring Boot 3.3.5, MySQL 8.0, Redis 7, JUnit 5, Testcontainers.
- Money is `long amountMinor` plus an ISO currency; database columns are `BIGINT`; never use floats.
- `orderNo` is **globally unique across merchants**, as guaranteed by the business system. Keep `uk_order_no`; do **not** introduce `paymentRef`.
- `merchant_id` is the platform tenant (from the authenticated principal). `channel_merchant_id` is the acquiring-channel merchant account (from channel configuration).
- POS orders always use SKU lines. Web/H5/API orders may use SKU lines or amount-only lines.
- `orderLineMode` is `SKU_LINES` or `AMOUNT_ONLY`. It is inferred from the request when omitted.
- Amount-only orders create one synthetic allocation item (`sku = "__ORDER__"`, qty 1, amount) so the existing refund invariants still apply. Phase 1 supports full refunds for amount-only orders; partial amount refunds are P0-5.
- `terminalType` is `POS`, `WEB`, `H5`, or `API`; it defaults to `POS` for backward compatibility.
- Terminal rules are **server-side policy**, not hardcoded branches. `orders.terminal-policies` defines allowed line modes, inventory mode, and required retail context per terminal type.
- `terminalType` is taken from the authenticated credential when present; a request value must match it. A conflicting value is rejected, so a POS client cannot claim `WEB` to bypass inventory or SKU rules.
- POS orders require `storeId`, `terminalId`, and `basketId`. Web/H5/API orders may omit them.
- Inventory is optional. POS uses the local store pool; deployments without local stock select `inventory.mode=none`. Amount-only orders never reserve inventory.
- The unique index is for idempotency and data integrity, **not** a lock. Order locking remains the Redis lock keyed by order id.
- Existing API paths and JSON fields stay backward compatible. New fields are optional and additive.
- All committed text (code comments, Javadoc, docs, commit messages) is English.
- TDD red-green-refactor: write the failing test first, confirm the expected failure, then write the minimum production code. Never change an existing test assertion to make production code pass.
- Schema changes are owned by Flyway. `spring.jpa.hibernate.ddl-auto` stays `none`.

## Review Focus

1. **POS backward compatibility.** An existing POS request without `terminalType` must behave exactly as before, still require store/terminal/basket, still require SKU items, and still reserve local inventory. Tests live in Tasks 2 and 3.
2. **Terminal-type spoofing.** A credential bound to `POS` must not be able to send `terminalType=WEB` to bypass inventory or SKU rules; the request must be rejected. Tests live in Task 3.
3. **Web/H5 creation.** A web or H5 request must support SKU lines with partial refunds and amount-only lines with full refunds, without a store, POS terminal, or basket. Tests live in Tasks 3, 3A, 5, and 7.
4. **Amount-only allocation.** An amount-only order must create one synthetic allocation item whose `refundableAmountMinor` equals the paid amount, so a full refund succeeds without `PriceCatalog` or inventory. Tests live in Task 3A.
5. **Tenant versus acquiring merchant.** Callback validation must compare the callback merchant to `channel_merchant_id`, while merchant-facing authorization uses `merchant_id`. Existing rows are backfilled with `channel_merchant_id = merchant_id`. Tests live in Task 2.
6. **Scoped basket guard.** The same `basketId` under different merchants or stores must be allowed; the same merchant/store/basket while `PAYING` must be rejected. Tests live in Task 4.
7. **Inventory disabled.** `inventory.mode=none` must not write reservations or shortfall events, and PAY_FAILED/refund transitions must still succeed. Tests live in Task 5.

---

## 1. Context and decision

Real payment-gateway integration is **not** a gap. `channel-spi` is the deliberate seam: a channel team implements `PaymentGatewayAdapter` and `WebhookAdapter`; the core stays unchanged.

The platform serves POS, web, and H5 clients. All of them create orders with SKU lines because partial refunds need allocation rows. The current model incorrectly assumes every order has a POS store, terminal, basket, and local inventory reservation. It also stores the acquiring-channel merchant in `merchant_id`, so the field cannot serve as the tenant.

Phase 1 fixes those assumptions without changing the FSM or the refund invariants.

---

## 2. Roadmap and priority

### 2.1 Priority table

> 🔴 **MUST READ — decision owner.** Approve the P0/P1/P2 split before Phase 1 starts.

| ID | Gap | Why it blocks reuse | Priority |
| --- | --- | --- | --- |
| P0-1 | Order creation assumes POS store/terminal/basket and mandatory local inventory; no amount-only mode; gateway cannot receive SKU lines | Web/H5 clients without SKU cannot create orders; channels that accept SKU details cannot receive them | P0 |
| P0-2 | `merchant_id` is the acquiring-channel merchant; the active basket guard is global | The tenant cannot be isolated; different stores collide on basket ids | P0 |
| P0-3 | No outbound merchant notification | Merchants must poll; only needed if external merchant systems require server-to-server callbacks | P0 (deferred) |
| P0-4 | No adapter conformance kit or capability declaration | “Implement the SPI” is not enough to guarantee a new channel behaves correctly | P0 |
| P0-5 | Refund API does not honor a client `Idempotency-Key`; no amount-based refund | A platform refunds by amount and retries safely | P0 |
| P1-1 | Outbox sweeper and rate limiter are not multi-instance safe | A platform normally runs more than one instance | P1 |
| P1-2 | Channel/merchant configuration is static startup YAML | Per-merchant channel credentials and routing need a dynamic source | P1 |
| P1-3 | FSM and pipeline live inside the deployable `payment-service` module | A platform cannot depend on a clean core library or starter | P1 |
| P1-4 | No payment-domain metrics, health indicators, or pluggable P1 alerts | Production operations cannot see stuck payments or outbox lag | P1 |
| P1-5 | SPI assumes synchronous QR initiation and universal close/query/refund support | Redirect, app-SDK, and async-initiation channels cannot be expressed | P1 |
| P1-6 | No settlement, clearing, fee, or chargeback model | A full payment platform needs these; if intentionally external, document the boundary | P1 |
| P1-7 | Security and API contract loose ends | Per-merchant API keys, key rotation, 201/200, 400/404, manager scope | P1 |
| P2-1 | Test and documentation gaps | `InventoryReconciler`, some FSM branches, lock TTL, traceability contradictions | P2 |
| P2-2 | Payment methods and currencies are limited to aggregated QR and one channel currency | Card, wallet, installments, and multi-currency need model work | P2 |
| P2-3 | Persistence is JPA + MySQL-native SQL with no storage port | A platform cannot replace the store without a refactor | P2 |
| P2-4 | No data-retention, PII, or audit-export policy | Platform operations and compliance need it | P2 |
| P2-5 | E2E coverage is partial | Only 4 of 10 illegal calls; no 64KB/413 control | P2 |

### 2.2 Execution order and gates

> 🔴 **MUST READ — decision owner.** Approve the phase order and the gate for each phase.

| Phase | Work | Gate before moving on |
| --- | --- | --- |
| 1 | **P0-1 + P0-2** (this plan) | Migration verified; POS/web/H5 creation tests green; `./mvnw verify` green |
| 2 | **P0-4** adapter conformance kit, template module, capability declaration | A stub third-party adapter can be onboarded without touching core code |
| 3 | **P0-5** refund idempotency; **P0-3** only if external merchant callbacks are confirmed | A merchant can retry a refund safely; callbacks are signed and retried if required |
| 4 | **P1** by deployment shape | Multi-instance safety first if horizontally scaled; core module extraction first if sold as a platform |
| 5 | **P2** hardening | Documentation and operational runbooks complete |

Phase 1 is detailed below. Later phases get their own plan documents; this document is the roadmap they cite.

---

## 3. Target design for P0-1 and P0-2

### 3.1 Identifiers and ownership

> 🔴 **MUST READ — decision owner.** `orderNo` stays globally unique; the tenant/acquirer split is the core change.

**Decision.** No `paymentRef`. The business system guarantees `orderNo` is globally unique across merchants, so the existing order number remains the gateway idempotency key, the callback correlation key, and the merchant-facing key.

| Field | Scope | Source | Used by |
| --- | --- | --- | --- |
| `t_order.id` | Internal | Database | All internal joins and outbox aggregates |
| `order_no` | Globally unique | Business system | Gateway calls, webhook correlation, merchant API paths, audit |
| `merchant_id` | Tenant | Authenticated principal | Tenant scoping and visibility |
| `channel_merchant_id` | Per channel account | `GatewayProperties` channel configuration | Callback merchant validation, adapter configuration |
| `terminal_type` | Client type | Request, default `POS` | Order creation validation, inventory policy, response |
| `order_line_mode` | SKU or amount-only | Request, inferred when omitted | Price source, allocation, gateway line items, response |
| `store_id`, `terminal_id` | Optional retail context | Request; required for POS | POS visibility and audit |
| `basket_id` | Optional retail context | Request; required for POS | Active basket guard, scoped by tenant/store |

Identifier rules:

- `orderNo` is resolved globally. Merchant-facing services still enforce visibility with `principal.merchantId() == order.merchantId()`.
- Callback validation compares the callback merchant to `order.channelMerchantId()`, not to the tenant.
- The active basket guard is scoped to `(merchant_id, store_id, basket_id)` and only applies when a basket id is present.
- The unique index on `order_no` is for idempotency and data integrity; it is not used as a lock.

### 3.2 Terminal context and order lines

> 🔴 **MUST READ — decision owner.** POS always has SKU lines; web/H5/API may have SKU lines or amount-only lines.

| Terminal type | Line mode | Store / terminal / basket | Inventory |
| --- | --- | --- | --- |
| `POS` | `SKU_LINES` only | Required | Local store pool |
| `WEB` | `SKU_LINES` or `AMOUNT_ONLY` | Optional | No local reservation by default |
| `H5` | `SKU_LINES` or `AMOUNT_ONLY` | Optional | No local reservation by default |
| `API` | `SKU_LINES` or `AMOUNT_ONLY` | Optional | No local reservation by default |

The table above is the **shipped default policy**. It is configuration, not hardcoded branches:

```yaml
orders:
  default-terminal-type: POS
  terminal-policies:
    POS:
      allowed-line-modes: [SKU_LINES]
      inventory-mode: LOCAL
      require-store: true
      require-terminal: true
      require-basket: true
    WEB:
      allowed-line-modes: [SKU_LINES, AMOUNT_ONLY]
      inventory-mode: NONE
      require-store: false
      require-terminal: false
      require-basket: false
    H5:
      allowed-line-modes: [SKU_LINES, AMOUNT_ONLY]
      inventory-mode: NONE
      require-store: false
      require-terminal: false
      require-basket: false
    API:
      allowed-line-modes: [SKU_LINES, AMOUNT_ONLY]
      inventory-mode: NONE
      require-store: false
      require-terminal: false
      require-basket: false
```

Rules:

- `terminalType` is resolved from the authenticated credential when it carries one. A request value that conflicts with the credential is rejected with 403. If the credential has no terminal type, the request may select one only from the configured policies; otherwise `orders.default-terminal-type` applies.
- `orderLineMode` is optional; when omitted, infer it from the request: `items` → `SKU_LINES`, `amountMinor` → `AMOUNT_ONLY`. The resolved mode must be in the terminal policy's `allowed-line-modes`.
- `items` and `amountMinor` are mutually exclusive. Exactly one must be present.
- `SKU_LINES` requires `items`. `AMOUNT_ONLY` requires a positive `amountMinor`.
- `PriceCatalog` remains the server-side price source for SKU mode; clients never supply prices.
- Amount-only mode uses `amountMinor` and an optional `description`; it does not call `PriceCatalog`.
- Amount-only mode creates one synthetic allocation item: `sku = "__ORDER__"`, `qty = 1`, `unitPriceMinor = amountMinor`. The existing paid-amount allocation and full-refund path work unchanged.
- `require-store`, `require-terminal`, and `require-basket` in the policy determine the required retail context. The shipped POS policy requires all three; web/H5/API do not.
- `inventory-mode` in the policy determines whether the local inventory port is used. The shipped POS policy uses `LOCAL`; web/H5/API use `NONE`. Amount-only orders never reserve inventory regardless of policy.
- Partial amount refunds for amount-only orders are P0-5, not Phase 1.

### 3.3 Inventory as a port

```java
public interface InventoryPort {
    boolean enabled();
    InventoryReservationResult reserve(OrderSnapshot order, List<OrderItemSnapshot> items);
    void consume(long orderId);
    void release(long orderId);
    boolean hasOpenReservations(long orderId);
}
```

- `LocalInventoryService` is the current `InventoryService`, selected with `inventory.mode=local` (default).
- `NoopInventoryService` is selected with `inventory.mode=none`; `reserve` returns `reserved=true` with no reservation ids, and `consume`/`release` are no-ops.
- `inventory.mode` selects the implementation; the terminal policy's `inventory-mode` decides whether an order calls it. Both must allow local stock for a reservation to happen.
- `OrderService` reserves only when the resolved terminal policy's `inventory-mode` is `LOCAL`, `orderLineMode == SKU_LINES`, and the port is enabled. The shipped policy does this only for POS; web/H5/API and all amount-only orders do not reserve local stock in Phase 1.
- The `CONSUME_INVENTORY` and `RELEASE_INVENTORY` action handlers depend on `InventoryPort`, so a no-op deployment never touches inventory tables.
- `InventoryReconciler`, `InventoryCommandProcessor`, and `ReservationReaper` stay local-only. They may still be registered in no-op mode because they find no rows.

### 3.4 Gateway line items

The current `InitiatePaymentCommand` carries only `orderNo`, `amountMinor`, and `currency`. Add optional line items:

```java
public record GatewayLineItem(String sku, String name, int qty, long unitPriceMinor) {}

public record InitiatePaymentCommand(
        String orderNo, long amountMinor, String currency, List<GatewayLineItem> lineItems) {

    public InitiatePaymentCommand(String orderNo, long amountMinor, String currency) {
        this(orderNo, amountMinor, currency, List.of());
    }
}
```

- For `SKU_LINES` orders, `OrderService` builds line items from the persisted `t_order_item` rows: `sku`, `qty`, `unitPriceMinor`; `name` may be `null` in Phase 1.
- For `AMOUNT_ONLY` orders, `OrderService` sends an empty line-item list. The synthetic `__ORDER__` item is an internal allocation row, not a gateway line item.
- `FakePaymentGateway` ignores line items or records them for tests.
- A channel adapter may send them to the provider or ignore them. JD Pay can receive SKU details when the channel supports them.
- The three-argument constructor keeps existing adapter code source-compatible.

### 3.5 API compatibility strategy

> 🔴 **MUST READ — decision owner.** Confirm that existing POS clients see no breaking change.

| Surface | Change | Compatibility |
| --- | --- | --- |
| `POST /api/v1/pos/orders` | Add optional `terminalType`, `orderLineMode`, `amountMinor`, and `description`; make `storeId`, `terminalId`, `basketId` optional at the DTO level | Existing POS requests default to `POS` and still require those fields in the service |
| `items` | Required for POS and for `SKU_LINES`; mutually exclusive with `amountMinor` | Existing POS requests keep sending `items` |
| `CreateOrderResponse` / `OrderResponse` | Add `terminalType` and `orderLineMode` | Additive JSON fields; existing clients ignore them |
| Merchant API paths | `orderNo` remains globally unique; visibility checks use `merchant_id` | Single-tenant and multi-tenant clients unchanged |
| Webhook paths | `orderNo` still identifies the order; merchant validation compares `channelMerchantId` | Existing in-flight orders work after the backfill |
| Internal status-check | Path and body unchanged; no disambiguator needed | `orderNo` is globally unique |
| Gateway SPI | Optional `lineItems`; three-argument constructor retained | Existing adapters compile and run |

Error rules:

- Same `orderNo`, same content → duplicate response (`duplicate=true`, 201 retained).
- Same `orderNo`, different content → `DuplicateOrderException` (409).
- Request `terminalType` conflicts with the credential's terminal type → `ForbiddenException` (403).
- Request `orderLineMode` is not allowed by the terminal policy → `InvalidOrderException` (400).
- POS missing `storeId`, `terminalId`, or `basketId` (per policy) → `InvalidOrderException` (400).
- POS sending `amountMinor` without `items` (per default policy) → `InvalidOrderException` (400).
- Both `items` and `amountMinor` present, or neither → `InvalidOrderException` (400).
- `SKU_LINES` without `items`, or `AMOUNT_ONLY` without `amountMinor` → `InvalidOrderException` (400).
- WEB/H5/API without retail context → allowed.
- Unknown order → 404.
- No existing error code changes.

---

## 4. Schema changes (Flyway V3)

> ⚪ **DETAIL — implementation reference.** The decision owner only needs to know that V3 adds four columns, backfills one, makes retail context nullable, and rebuilds the basket guard.

### 4.1 V3 migration

Create `payment-service/src/main/resources/db/migration/V3__tenant_and_terminal_context.sql`:

```sql
-- Separate the platform tenant from the acquiring-channel merchant and make the
-- retail context optional for web/H5/API orders.

ALTER TABLE t_order
    ADD COLUMN channel_merchant_id VARCHAR(64) NULL AFTER merchant_id,
    ADD COLUMN terminal_type VARCHAR(16) NOT NULL DEFAULT 'POS' AFTER terminal_id,
    ADD COLUMN order_line_mode VARCHAR(16) NOT NULL DEFAULT 'SKU_LINES' AFTER terminal_type,
    ADD COLUMN description VARCHAR(255) NULL AFTER currency;

UPDATE t_order SET channel_merchant_id = merchant_id WHERE channel_merchant_id IS NULL;

ALTER TABLE t_order
    MODIFY COLUMN store_id VARCHAR(64) NULL,
    MODIFY COLUMN terminal_id VARCHAR(64) NULL,
    MODIFY COLUMN basket_id VARCHAR(64) NULL;

-- Replace the global basket guard with a tenant/store-scoped one.
ALTER TABLE t_order DROP INDEX uk_active_basket;
ALTER TABLE t_order DROP COLUMN active_basket_key;
ALTER TABLE t_order
    ADD COLUMN active_basket_key VARCHAR(200)
        GENERATED ALWAYS AS (
            CASE
                WHEN status IN ('PAYING', 'AMOUNT_MISMATCH')
                     AND basket_id IS NOT NULL
                     AND store_id IS NOT NULL
                THEN CONCAT(merchant_id, ':', store_id, ':', basket_id)
                ELSE NULL
            END
        ) STORED;
ALTER TABLE t_order ADD UNIQUE KEY uk_active_basket (active_basket_key);

ALTER TABLE t_order ADD KEY idx_order_tenant_basket (merchant_id, store_id, basket_id);

ALTER TABLE t_order MODIFY COLUMN channel_merchant_id VARCHAR(64) NOT NULL;
```

Notes:

- `uk_order_no` is unchanged; `orderNo` remains globally unique.
- The migration must run **before** the new application version.
- Backfilling `channel_merchant_id = merchant_id` preserves existing callback validation.
- The table rebuild for the generated column may lock; schedule a maintenance window for the reference deployment.

### 4.2 Entity and snapshot changes

`TerminalType`:

```java
public enum TerminalType {
    POS,
    WEB,
    H5,
    API
}
```

`OrderLineMode`:

```java
public enum OrderLineMode {
    SKU_LINES,
    AMOUNT_ONLY
}
```

`OrderEntity`:

- Add `channelMerchantId` (`channel_merchant_id`, length 64, nullable=false).
- Add `terminalType` (`terminal_type`, `TerminalType`, nullable=false, default `POS`).
- Add `orderLineMode` (`order_line_mode`, `OrderLineMode`, nullable=false, default `SKU_LINES`).
- Add `description` (`description`, length 255).
- Keep `orderNo` unique.
- Make `storeId`, `terminalId`, `basketId` nullable.

`OrderSnapshot`:

- Append `String channelMerchantId`, `TerminalType terminalType`, `OrderLineMode orderLineMode`, and `String description` at the end (after `refunds`) to avoid reordering the existing components.
- Update every `new OrderSnapshot(...)` call site: `InventoryServiceTest`, `DomainModelTest`, `TransitionContextFixture`, and `OrderMapper`.

`OrderMapper` maps the four new fields.

`OrderRepository`:

```java
List<OrderEntity> findByMerchantIdAndStoreIdAndBasketId(
        String merchantId, String storeId, String basketId);
```

The global `findByOrderNo` stays, because `orderNo` is globally unique.

### 4.3 Backfill verification queries

```sql
SELECT COUNT(*) FROM t_order WHERE channel_merchant_id IS NULL;    -- 0
SELECT COUNT(*) FROM t_order WHERE terminal_type NOT IN ('POS','WEB','H5','API'); -- 0
SELECT COUNT(*) FROM t_order WHERE order_line_mode NOT IN ('SKU_LINES','AMOUNT_ONLY'); -- 0
SELECT COUNT(*) FROM (
    SELECT active_basket_key FROM t_order
    WHERE active_basket_key IS NOT NULL
    GROUP BY active_basket_key HAVING COUNT(*) > 1
) duplicate_baskets;                                               -- 0
```

---

## 5. Migration runbook

> ⚪ **DETAIL — implementation reference.** Use this during the deployment. Approve the maintenance window and the rollback rule: rollback is safe only before web/H5 orders or non-POS null context is written.

### 5.1 Pre-flight

1. Take a logical backup of `t_order` and `t_order_item`.
2. Confirm `order_no` is globally unique:
   ```sql
   SELECT order_no, COUNT(*) FROM t_order GROUP BY order_no HAVING COUNT(*) > 1;
   ```
3. Confirm the existing `merchant_id` value used in tokens matches the stored `t_order.merchant_id`. Existing rows keep their current value as the tenant and copy it to `channel_merchant_id`. If the deployment previously used different tenant and acquiring ids, provide a mapping before enabling visibility checks.
4. Confirm no active basket collision will appear after scoping:
   ```sql
   SELECT merchant_id, store_id, basket_id, COUNT(*) FROM t_order
   WHERE status IN ('PAYING', 'AMOUNT_MISMATCH') AND basket_id IS NOT NULL
   GROUP BY merchant_id, store_id, basket_id HAVING COUNT(*) > 1;
   ```
5. Announce a short write pause. The generated-column rebuild is the only locking step.

### 5.2 Apply

1. Deploy the V3 migration with the application stopped, or run `flyway migrate` separately.
2. Run the verification queries in §4.3.
3. Start the new application version.
4. Confirm startup validation passes (channel adapters, action handlers, scheduler wiring).

### 5.3 Smoke checks

- Create a POS order without `terminalType`; assert it defaults to `POS`, requires store/terminal/basket, and reserves inventory.
- Create a WEB order with SKU lines and no store/terminal/basket; assert it succeeds and creates no inventory reservation.
- Create an H5 order with `amountMinor` and no items; assert it creates one `__ORDER__` item, no inventory reservation, and no `PriceCatalog` call.
- Create a POS order with `amountMinor` and no items; assert it is rejected.
- Create an H5 order with the same `orderNo` under a different merchant; assert it is rejected by the global `uk_order_no`.
- Create the same `basketId` under two different merchants; assert both succeed. Create the same basket under the same merchant/store while `PAYING`; assert `ACTIVE_PAYMENT_EXISTS`.
- Post a webhook whose merchant is the channel merchant; assert it matches. Post one with the tenant id; assert it is stored and alerted as a mismatch.

### 5.4 Rollback

Rollback is safe only before any web/H5 order or non-POS null context is written. Otherwise deploy a forward fix.

```sql
ALTER TABLE t_order DROP INDEX uk_active_basket;
ALTER TABLE t_order DROP COLUMN active_basket_key;
ALTER TABLE t_order
    ADD COLUMN active_basket_key VARCHAR(64)
        GENERATED ALWAYS AS (
            CASE WHEN status IN ('PAYING', 'AMOUNT_MISMATCH') THEN basket_id ELSE NULL END
        ) STORED;
ALTER TABLE t_order ADD UNIQUE KEY uk_active_basket (active_basket_key);

ALTER TABLE t_order
    DROP COLUMN channel_merchant_id,
    DROP COLUMN terminal_type,
    DROP COLUMN order_line_mode,
    DROP COLUMN description;

ALTER TABLE t_order
    MODIFY COLUMN store_id VARCHAR(64) NOT NULL,
    MODIFY COLUMN terminal_id VARCHAR(64) NOT NULL,
    MODIFY COLUMN basket_id VARCHAR(64) NOT NULL;
```

If the rollback fails because new rows have null retail context, stop and restore the pre-migration backup; do not force the schema.

### 5.5 Production expand/contract appendix

For zero-downtime deployment:

- **V3a:** add nullable `channel_merchant_id`, add `terminal_type` with default, backfill `channel_merchant_id`, add the new basket guard, keep the old columns `NOT NULL`.
- **Deploy** the new code, which writes `channel_merchant_id`, `terminal_type`, and tenant `merchant_id`.
- **V3b:** make retail context nullable, enforce `channel_merchant_id NOT NULL`, and drop nothing else.

During the window between V3a and V3b, web/H5 orders with null retail context are still rejected by the old `NOT NULL` constraints; schedule the cutover accordingly.

---

## 6. Implementation plan

### Task 1: V3 schema, terminal type, order line mode, and persistence fields

**Files:**
- Create: `payment-service/src/main/resources/db/migration/V3__tenant_and_terminal_context.sql`
- Create: `payment-service/src/main/java/com/resilientpay/payment/domain/order/TerminalType.java`
- Create: `payment-service/src/main/java/com/resilientpay/payment/domain/order/OrderLineMode.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/persistence/entity/OrderEntity.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/domain/order/OrderSnapshot.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/persistence/mapper/OrderMapper.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/persistence/repository/OrderRepository.java`
- Test: `payment-service/src/test/java/com/resilientpay/payment/persistence/SchemaMigrationTest.java`
- Test: `payment-service/src/test/java/com/resilientpay/payment/persistence/PersistenceRoundTripTest.java`

**Interfaces:**
- Produces: `TerminalType { POS, WEB, H5, API }`
- Produces: `OrderLineMode { SKU_LINES, AMOUNT_ONLY }`
- Produces: `OrderSnapshot.channelMerchantId()`, `terminalType()`, `orderLineMode()`, `description()`
- Produces: `OrderRepository.findByMerchantIdAndStoreIdAndBasketId(String, String, String)`

- [ ] **Step 1: Write the failing schema test**

Add to `SchemaMigrationTest`:

```java
@Test
void p0_2_schemaContainsTenantAndTerminalContext() {
    assertThat(nullable("t_order", "channel_merchant_id")).isEqualTo("NO");
    assertThat(nullable("t_order", "terminal_type")).isEqualTo("NO");
    assertThat(nullable("t_order", "order_line_mode")).isEqualTo("NO");
    assertThat(nullable("t_order", "description")).isEqualTo("YES");
    assertThat(nullable("t_order", "store_id")).isEqualTo("YES");
    assertThat(nullable("t_order", "terminal_id")).isEqualTo("YES");
    assertThat(nullable("t_order", "basket_id")).isEqualTo("YES");
    assertThat(indexExists("t_order", "uk_order_no")).isTrue();
    assertThat(indexExists("t_order", "uk_active_basket")).isTrue();
}
```

Add private helpers `nullable(table, column)` and `indexExists(table, index)` using `information_schema`.

- [ ] **Step 2: Run the test to verify it fails**

Run: `./mvnw -pl payment-service -Dtest=SchemaMigrationTest test`
Expected: FAIL because `channel_merchant_id` and `terminal_type` do not exist and retail context is still `NOT NULL`.

- [ ] **Step 3: Add V3 and the domain fields**

Create the migration from §4.1. Add `TerminalType`, `OrderLineMode`, the four `OrderSnapshot` components at the end, the `OrderEntity` fields and accessors, the `OrderMapper` mapping, and the scoped basket repository method.

`OrderEntity.terminalType` must initialize to `TerminalType.POS` and `orderLineMode` to `OrderLineMode.SKU_LINES` so existing constructors never insert null.

- [ ] **Step 4: Add the round-trip test**

Add to `PersistenceRoundTripTest`:

```java
@Test
void p0_2_orderRoundTripsTenantAndTerminalContext() {
    OrderEntity order = newOrder();
    order.setChannelMerchantId("ACQ-1");
    order.setTerminalType(TerminalType.WEB);
    order.setOrderLineMode(OrderLineMode.AMOUNT_ONLY);
    order.setDescription("platform order");
    orders.saveAndFlush(order);

    OrderEntity reloaded = orders.findByOrderNo(order.getOrderNo()).orElseThrow();
    assertThat(reloaded.getChannelMerchantId()).isEqualTo("ACQ-1");
    assertThat(reloaded.getTerminalType()).isEqualTo(TerminalType.WEB);
    assertThat(reloaded.getOrderLineMode()).isEqualTo(OrderLineMode.AMOUNT_ONLY);
    assertThat(reloaded.getDescription()).isEqualTo("platform order");
}
```

- [ ] **Step 5: Run both tests**

Run: `./mvnw -pl payment-service -Dtest=SchemaMigrationTest,PersistenceRoundTripTest test`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add payment-service/src/main/resources/db/migration/V3__tenant_and_terminal_context.sql \
  payment-service/src/main/java/com/resilientpay/payment/domain/order/TerminalType.java \
  payment-service/src/main/java/com/resilientpay/payment/domain/order/OrderLineMode.java \
  payment-service/src/main/java/com/resilientpay/payment/persistence/entity/OrderEntity.java \
  payment-service/src/main/java/com/resilientpay/payment/domain/order/OrderSnapshot.java \
  payment-service/src/main/java/com/resilientpay/payment/persistence/mapper/OrderMapper.java \
  payment-service/src/main/java/com/resilientpay/payment/persistence/repository/OrderRepository.java \
  payment-service/src/test/java/com/resilientpay/payment/persistence/SchemaMigrationTest.java \
  payment-service/src/test/java/com/resilientpay/payment/persistence/PersistenceRoundTripTest.java
git commit -m "feat: add tenant and terminal context to orders"
```

---

### Task 2: Separate tenant merchant from acquiring merchant

**Files:**
- Modify: `payment-service/src/main/java/com/resilientpay/payment/service/OrderCommand.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/service/OrderService.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/service/CallbackCorrelationService.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/service/PaymentPipeline.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/web/PosOrderController.java`
- Test: `payment-service/src/test/java/com/resilientpay/payment/service/OrderServiceTest.java`
- Test: `payment-service/src/test/java/com/resilientpay/payment/service/CallbackCorrelationServiceTest.java` (new)

**Interfaces:**
- Produces: `OrderCommand.merchantId()`, `terminalType()`
- Consumes: Task 1 `channelMerchantId`, `terminalType`
- Produces: callback validation against `channelMerchantId`

- [ ] **Step 1: Write the failing tenant/acquiring tests**

Add to `OrderServiceTest`:

```java
@Test
void p0_2_merchantComesFromTheCommandAndChannelMerchantFromConfig() {
    var order = orders.create(command("TENANT-A", orderNo));

    assertThat(order.merchantId()).isEqualTo("TENANT-A");
    assertThat(order.channelMerchantId()).isEqualTo("M001");
}
```

Create `CallbackCorrelationServiceTest`:

```java
@Test
void p0_2_callbackMerchantIsValidatedAgainstTheChannelMerchant() {
    OrderEntity order = persistedOrder("TENANT-A", "order-1", "ACQ-1", "tx-1");

    assertThat(service.correlate("order-1", "tx-1", "ACQ-1"))
            .isEqualTo(CorrelationResult.MATCHED);
    assertThat(service.correlate("order-1", "tx-1", "TENANT-A"))
            .isEqualTo(CorrelationResult.MISMATCH);
}
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./mvnw -pl payment-service -Dtest=OrderServiceTest#p0_2_merchantComesFromTheCommandAndChannelMerchantFromConfig,CallbackCorrelationServiceTest test`
Expected: FAIL because `merchant_id` still comes from channel configuration and callback validation compares the tenant.

- [ ] **Step 3: Add the command fields and creation path**

Add `String merchantId` and `TerminalType terminalType` to `OrderCommand`. Keep existing constructors and default `merchantId` to `null`, `terminalType` to `POS`.

In `OrderService`:

- Use `command.merchantId()` for `order.setMerchantId(...)`; if null, fall back to the channel merchant for demo/test compatibility and log a warning.
- Set `order.setChannelMerchantId(channel.getMerchantId())`.
- Set `order.setTerminalType(command.terminalType())`.
- Keep the order-number idempotency key global; do not change it.

In `PosOrderController.create`, pass `principal.merchantId()` and `body.terminalType()` (default `POS`).

- [ ] **Step 4: Fix callback and amount matching**

In `CallbackCorrelationService`, compare the callback merchant to `order.getChannelMerchantId()`.

In `PaymentPipeline.amountMatches`, compare `claimed.merchantId()` to `order.channelMerchantId()`, not `order.merchantId()`.

- [ ] **Step 5: Run the affected tests**

Run: `./mvnw -pl payment-service -Dtest=OrderServiceTest,CallbackCorrelationServiceTest,PaymentPipelineTest,WebhookControllerTest test`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add payment-service/src/main/java/com/resilientpay/payment/service/OrderCommand.java \
  payment-service/src/main/java/com/resilientpay/payment/service/OrderService.java \
  payment-service/src/main/java/com/resilientpay/payment/service/CallbackCorrelationService.java \
  payment-service/src/main/java/com/resilientpay/payment/service/PaymentPipeline.java \
  payment-service/src/main/java/com/resilientpay/payment/web/PosOrderController.java \
  payment-service/src/test/java/com/resilientpay/payment/service/OrderServiceTest.java \
  payment-service/src/test/java/com/resilientpay/payment/service/CallbackCorrelationServiceTest.java
git commit -m "feat: separate tenant merchant from acquiring merchant"
```

---

### Task 3: Accept POS, web, H5, and API terminal context

**Files:**
- Modify: `payment-service/src/main/java/com/resilientpay/payment/web/dto/PosDtos.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/web/PosOrderController.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/service/OrderService.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/service/PriceCatalog.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/web/OrderQueryController.java` (response only)
- Create: `payment-service/src/main/java/com/resilientpay/payment/config/OrderTerminalProperties.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/web/AuthPrincipal.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/web/TokenService.java`
- Modify: `payment-service/src/main/resources/application.yml`
- Test: `payment-service/src/test/java/com/resilientpay/payment/service/OrderServiceTest.java`
- Test: `payment-service/src/test/java/com/resilientpay/payment/web/PosOrderControllerTest.java`

**Interfaces:**
- Produces: `CreateOrderRequest.terminalType` (optional, default `POS`)
- Produces: optional `storeId`, `terminalId`, `basketId` at the DTO level
- Produces: `terminalType` in `CreateOrderResponse` and `OrderResponse`

- [ ] **Step 1: Write the failing terminal-context tests**

Add to `OrderServiceTest`:

```java
@Test
void p0_1_posOrderStillRequiresStoreTerminalAndBasket() {
    assertThatThrownBy(() -> orders.create(posCommandWithoutBasket(orderNo)))
            .isInstanceOf(InvalidOrderException.class);
}

@Test
void p0_1_webOrderCreatesWithoutRetailContextAndKeepsSkuLines() {
    var order = orders.create(webCommand(orderNo, List.of(new ItemCommand("SKU-1", 2))));

    assertThat(order.terminalType()).isEqualTo(TerminalType.WEB);
    assertThat(order.storeId()).isNull();
    assertThat(order.terminalId()).isNull();
    assertThat(order.basketId()).isNull();
    assertThat(order.items()).hasSize(1);
}

@Test
void p0_1_posCredentialCannotSpoofWebTerminalTypeToSkipInventoryOrSku() {
    var command = commandWithTerminalType("POS-CREDENTIAL", TerminalType.WEB, orderNo);

    assertThatThrownBy(() -> orders.create(command))
            .isInstanceOf(ForbiddenException.class);
}
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./mvnw -pl payment-service -Dtest=OrderServiceTest#p0_1_webOrderCreatesWithoutRetailContextAndKeepsSkuLines test`
Expected: FAIL because the DTO and validation still require store/terminal/basket for every order.

- [ ] **Step 3: Add the terminal policy and update validation**

Create `OrderTerminalProperties` bound to `orders.*` with:

```java
public class OrderTerminalProperties {
    private TerminalType defaultTerminalType = TerminalType.POS;
    private Map<TerminalType, TerminalPolicy> terminalPolicies = new LinkedHashMap<>();

    public record TerminalPolicy(
            Set<OrderLineMode> allowedLineModes,
            InventoryMode inventoryMode,
            boolean requireStore,
            boolean requireTerminal,
            boolean requireBasket) {}
}
```

Add `InventoryMode { LOCAL, NONE }` next to the policy record (or reuse the inventory mode enum from Task 5; if Task 5 is not done yet, define it here and let Task 5 consume it). Add the default YAML from §3.2 to `application.yml`.

Add a nullable `TerminalType terminalType` to `AuthPrincipal` and parse a `terminalType` claim in `TokenService`. Keep the claim optional so existing tokens still work. Add an `AuthPrincipal` constructor overload without the new field so existing tests and callers compile.

In `OrderService`:

- Resolve the effective terminal type: credential value if present; otherwise request value if allowed by `allowed-terminal-types`; otherwise `defaultTerminalType`.
- If the request supplies a terminal type that conflicts with the credential, throw `ForbiddenException`.
- Load the `TerminalPolicy` for the effective type. If absent, throw `InvalidOrderException`.
- Validate `orderLineMode` against `policy.allowedLineModes()`.
- Validate `requireStore`, `requireTerminal`, and `requireBasket` from the policy instead of hardcoding `type == POS`.
- Use `policy.inventoryMode()` instead of hardcoding local inventory.
- Keep the currency and item checks.

In `CreateOrderRequest`:

- Keep `terminalType` nullable; remove `@NotBlank` from `storeId`, `terminalId`, `basketId`; keep `@Size`.
- Keep `items` as `@NotEmpty` for now; Task 3A makes it conditional.

In `PriceCatalog.unitPriceMinor`, handle a null `storeId` by skipping the store-specific lookup and using the SKU/global price. Do not build a `"null:sku"` key.

In `PosOrderController.create`, pass `principal.terminalType()` and `body.terminalType()` into `OrderCommand`; the service resolves the conflict.

Make visibility checks null-safe in `OrderQueryService`, `ForceCloseService`, and `RefundService`: when the order has a null `storeId` or `terminalId`, skip that comparison instead of rejecting a merchant-only principal. The merchant check remains mandatory.

Include `terminalType` in `OrderService.assertSameContent`: the same `orderNo` with a different terminal type is a different order request, not a duplicate.

- [ ] **Step 4: Add `terminalType` to responses**

Add `terminalType` to `CreateOrderResponse` and `OrderResponse`. Read it from the snapshot. Existing fields keep their names.

- [ ] **Step 5: Run the affected tests**

Run: `./mvnw -pl payment-service -Dtest=OrderServiceTest,PosOrderControllerTest test`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add payment-service/src/main/java/com/resilientpay/payment/web/dto/PosDtos.java \
  payment-service/src/main/java/com/resilientpay/payment/web/PosOrderController.java \
  payment-service/src/main/java/com/resilientpay/payment/service/OrderService.java \
  payment-service/src/main/java/com/resilientpay/payment/web/OrderQueryController.java \
  payment-service/src/main/java/com/resilientpay/payment/config/OrderTerminalProperties.java \
  payment-service/src/main/java/com/resilientpay/payment/web/AuthPrincipal.java \
  payment-service/src/main/java/com/resilientpay/payment/web/TokenService.java \
  payment-service/src/main/resources/application.yml \
  payment-service/src/test/java/com/resilientpay/payment/service/OrderServiceTest.java \
  payment-service/src/test/java/com/resilientpay/payment/web/PosOrderControllerTest.java
git commit -m "feat: add policy-driven POS, web, H5, and API terminal context"
```

---

### Task 3A: Add amount-only orders for web/H5/API

**Files:**
- Modify: `payment-service/src/main/java/com/resilientpay/payment/web/dto/PosDtos.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/web/PosOrderController.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/service/OrderCommand.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/service/OrderService.java`
- Test: `payment-service/src/test/java/com/resilientpay/payment/service/OrderServiceTest.java`
- Test: `payment-service/src/test/java/com/resilientpay/payment/service/RefundServiceTest.java`

**Interfaces:**
- Produces: `CreateOrderRequest.amountMinor`, `description`, `orderLineMode`
- Produces: `OrderCommand.amountMinor()`, `description()`, `orderLineMode()`
- Produces: synthetic item `sku = "__ORDER__"`, `qty = 1`, `unitPriceMinor = amountMinor`
- Consumes: Task 1 `OrderLineMode`, `description`

- [ ] **Step 1: Write the failing amount-only tests**

Add to `OrderServiceTest`:

```java
@Test
void p0_1_amountOnlyWebOrderCreatesOneSyntheticAllocationItem() {
    var order = orders.create(amountOnlyWebCommand(orderNo, 12_345L, "platform order"));

    assertThat(order.orderLineMode()).isEqualTo(OrderLineMode.AMOUNT_ONLY);
    assertThat(order.orderAmountMinor()).isEqualTo(12_345L);
    assertThat(order.items()).singleElement().satisfies(item -> {
        assertThat(item.sku()).isEqualTo("__ORDER__");
        assertThat(item.qty()).isEqualTo(1);
        assertThat(item.unitPriceMinor()).isEqualTo(12_345L);
    });
}

@Test
void p0_1_amountOnlyOrderDoesNotReserveInventory() {
    var order = orders.create(amountOnlyWebCommand(orderNo, 500L, "platform order"));

    assertThat(inventory.hasOpenReservations(order.id())).isFalse();
}

@Test
void p0_1_posRejectsAmountOnlyOrders() {
    assertThatThrownBy(() -> orders.create(posAmountOnlyCommand(orderNo, 500L)))
            .isInstanceOf(InvalidOrderException.class);
}

@Test
void p0_1_itemsAndAmountTogetherAreRejected() {
    assertThatThrownBy(() -> orders.create(bothLinesCommand(orderNo)))
            .isInstanceOf(InvalidOrderException.class);
}
```

To prove the catalog is not consulted, add a dedicated test class `AmountOnlyOrderServiceTest` with `@MockBean PriceCatalog` whose `unitPriceMinor` throws. The test creates an amount-only order and asserts it succeeds; any catalog call fails the test. A locally constructed mock does not affect the injected service.

Add to `RefundServiceTest`:

```java
@Test
void p0_1_amountOnlyOrderCanBeFullyRefundedThroughItsSyntheticItem() {
    var order = createAmountOnlyOrder(10_000L);
    var item = order.items().get(0);

    var refund = refunds.initiateItemRefund(
            order.orderNo(), item.id(), 1, false, principal(order));

    assertThat(refund.amountMinor()).isEqualTo(10_000L);
}
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./mvnw -pl payment-service -Dtest=OrderServiceTest#p0_1_amountOnlyWebOrderCreatesOneSyntheticAllocationItem test`
Expected: FAIL because the DTO and `OrderCommand` have no amount-only fields.

- [ ] **Step 3: Add the amount-only path**

In `CreateOrderRequest`:

- Change `items` from `@NotEmpty` to optional `@Size(max = 100)`.
- Add `@Min(1) Long amountMinor`.
- Add `@Size(max = 255) String description`.
- Add `OrderLineMode orderLineMode` (nullable).

In `OrderCommand`, add `Long amountMinor`, `String description`, and `OrderLineMode orderLineMode`; keep the existing constructors and default them to `null`/`SKU_LINES`.

In `OrderService.validate`:

- Resolve `OrderLineMode mode = command.orderLineMode() == null
  ? (command.items().isEmpty() ? AMOUNT_ONLY : SKU_LINES)
  : command.orderLineMode();`
- Require exactly one of `items` / `amountMinor`.
- Reject a mode that is not in the effective terminal policy's `allowed-line-modes`. The shipped POS policy allows only `SKU_LINES`.
- `SKU_LINES` requires a non-empty `items`.
- `AMOUNT_ONLY` requires a positive `amountMinor`; `description` is optional and at most 255 characters.
- Keep the currency and retail-context checks from Task 3.

In `OrderService.insertAndReserve`:

- For `AMOUNT_ONLY`, set `orderAmountMinor = amountMinor`, create one `OrderItemEntity` with `sku="__ORDER__"`, `qty=1`, `unitPriceMinor=amountMinor`; do not call `PriceCatalog`.
- For `SKU_LINES`, keep the existing catalog loop.
- Set `order.setOrderLineMode(mode)` and `order.setDescription(command.description())`.
- Skip inventory reservation for `AMOUNT_ONLY`; Task 5 tightens the port call.

Extend `assertSameContent` to compare `orderLineMode`, `amountMinor`, and `description` for amount-only orders.

In `PaymentActionExecutor.allocatePaidAmount`, no change is needed: the synthetic item participates in the existing pro-rata allocation and receives the full paid amount because it is the only item.

- [ ] **Step 4: Add the response field**

Add `orderLineMode` and `description` to `CreateOrderResponse` and `OrderResponse`.

- [ ] **Step 5: Run the affected tests**

Run: `./mvnw -pl payment-service -Dtest=OrderServiceTest,RefundServiceTest,PosOrderControllerTest test`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add payment-service/src/main/java/com/resilientpay/payment/web/dto/PosDtos.java \
  payment-service/src/main/java/com/resilientpay/payment/web/PosOrderController.java \
  payment-service/src/main/java/com/resilientpay/payment/service/OrderCommand.java \
  payment-service/src/main/java/com/resilientpay/payment/service/OrderService.java \
  payment-service/src/test/java/com/resilientpay/payment/service/OrderServiceTest.java \
  payment-service/src/test/java/com/resilientpay/payment/service/RefundServiceTest.java
git commit -m "feat: add amount-only orders for web and H5"
```

---

### Task 4: Scope the active basket guard and duplicate detection

**Files:**
- Modify: `payment-service/src/main/java/com/resilientpay/payment/service/OrderService.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/persistence/repository/OrderRepository.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/service/DuplicatePaymentReconciler.java`
- Test: `payment-service/src/test/java/com/resilientpay/payment/service/OrderServiceTest.java`
- Test: `payment-service/src/test/java/com/resilientpay/payment/persistence/CasRepositoryTest.java`
- Test: `payment-service/src/test/java/com/resilientpay/payment/outbox/SchedulerTest.java`

**Interfaces:**
- Consumes: Task 1 scoped basket repository method
- Produces: basket uniqueness by `(merchant_id, store_id, basket_id)`
- Produces: duplicate-payment alerts keyed by the same triple

- [ ] **Step 1: Write the failing basket tests**

Add to `OrderServiceTest`:

```java
@Test
void p0_2_sameBasketUnderDifferentMerchantsIsAllowed() {
    orders.create(command("TENANT-A", "A-1", "basket-1"));
    orders.create(command("TENANT-B", "B-1", "basket-1"));
}

@Test
void p0_2_sameBasketUnderSameMerchantAndStoreIsRejectedWhilePaying() {
    orders.create(command("TENANT-A", "A-1", "basket-1"));

    assertThatThrownBy(() -> orders.create(command("TENANT-A", "A-2", "basket-1")))
            .isInstanceOf(ActivePaymentExistsException.class);
}
```

Add to `SchedulerTest`:

```java
@Test
void p0_2_duplicatePaymentAlertIsScopedByMerchantStoreAndBasket() {
    // Two PAID orders for the same basket under different merchants must not alert.
}
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./mvnw -pl payment-service -Dtest=OrderServiceTest#p0_2_sameBasketUnderDifferentMerchantsIsAllowed,CasRepositoryTest test`
Expected: FAIL because the generated basket key is global.

- [ ] **Step 3: Scope the basket lookup and guard**

In `OrderService`:

- `activeOrderForBasket` takes `merchantId`, `storeId`, and `basketId`; returns empty when `basketId` is null or `terminalType != POS`.
- Use `findByMerchantIdAndStoreIdAndBasketId` and filter `PAYING`/`AMOUNT_MISMATCH`.
- `translateConstraint` uses the same scoped lookup.

- [ ] **Step 4: Scope duplicate-payment detection**

Change `OrderRepository.findBasketsWithMultiplePaidOrders()` to group by `merchant_id, store_id, basket_id` and return a projection or `List<Object[]>`.

The query must add `AND basket_id IS NOT NULL` before grouping. Web/H5 orders have no basket, and grouping all null baskets together would create a false duplicate-payment alert.

Update `DuplicatePaymentReconciler` to alert with `merchantId`, `storeId`, and `basketId`.

- [ ] **Step 5: Run the affected tests**

Run: `./mvnw -pl payment-service -Dtest=OrderServiceTest,CasRepositoryTest,SchedulerTest test`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add payment-service/src/main/java/com/resilientpay/payment/service/OrderService.java \
  payment-service/src/main/java/com/resilientpay/payment/persistence/repository/OrderRepository.java \
  payment-service/src/main/java/com/resilientpay/payment/service/DuplicatePaymentReconciler.java \
  payment-service/src/test/java/com/resilientpay/payment/service/OrderServiceTest.java \
  payment-service/src/test/java/com/resilientpay/payment/persistence/CasRepositoryTest.java \
  payment-service/src/test/java/com/resilientpay/payment/outbox/SchedulerTest.java
git commit -m "feat: scope basket guard and duplicate detection by tenant and store"
```

---

### Task 5: Make inventory an optional port

**Files:**
- Create: `payment-service/src/main/java/com/resilientpay/payment/service/InventoryPort.java`
- Create: `payment-service/src/main/java/com/resilientpay/payment/service/NoopInventoryService.java`
- Create: `payment-service/src/main/java/com/resilientpay/payment/service/InventoryReservationResult.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/service/InventoryService.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/config/InventoryProperties.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/service/OrderService.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/service/PaymentActionHandlers.java`
- Modify: `payment-service/src/main/resources/application.yml`
- Test: `payment-service/src/test/java/com/resilientpay/payment/service/NoopInventoryServiceTest.java` (new)
- Test: `payment-service/src/test/java/com/resilientpay/payment/service/OrderServiceTest.java`
- Test: `payment-service/src/test/java/com/resilientpay/payment/service/PaymentPipelineTest.java`

**Interfaces:**
- Produces: `InventoryPort` (see §3.3)
- Produces: `InventoryReservationResult(boolean reserved, int shortfallQty, List<Long> reservationIds)`
- Produces: shared `InventoryMode { LOCAL, NONE }` (the same enum used by `OrderTerminalProperties`; do not create a second enum)

- [ ] **Step 1: Write the failing no-op tests**

Create `NoopInventoryServiceTest`:

```java
@Test
void p0_1_noopInventoryReserveReturnsReservedWithoutRows() {
    var port = new NoopInventoryService();
    var result = port.reserve(null, List.of());

    assertThat(result.reserved()).isTrue();
    assertThat(result.reservationIds()).isEmpty();
    assertThat(port.hasOpenReservations(1L)).isFalse();
}

@Test
void p0_1_noopInventoryConsumeAndReleaseAreNoOps() {
    var port = new NoopInventoryService();
    assertThatCode(() -> port.consume(1L)).doesNotThrowAnyException();
    assertThatCode(() -> port.release(1L)).doesNotThrowAnyException();
}
```

Add to `OrderServiceTest`:

```java
@Test
void p0_1_webOrderDoesNotReserveLocalInventory() {
    var order = orders.create(webCommand(orderNo, List.of(new ItemCommand("SKU-1", 1))));
    assertThat(inventory.hasOpenReservations(order.id())).isFalse();
}
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./mvnw -pl payment-service -Dtest=NoopInventoryServiceTest test`
Expected: FAIL because `InventoryPort` and `NoopInventoryService` do not exist.

- [ ] **Step 3: Add the port and implementations**

Create `InventoryPort` and `InventoryReservationResult`. Make `InventoryService` implement `InventoryPort`, return `InventoryReservationResult`, and add `enabled() { return true; }`. Add `NoopInventoryService` with `enabled() { return false; }` and no-op methods.

Add an `InventoryMode mode` field to `InventoryProperties`, default `LOCAL`, using the shared `InventoryMode` enum from Task 3. Annotate:

```java
@ConditionalOnProperty(prefix = "inventory", name = "mode",
        havingValue = "local", matchIfMissing = true)
```

on `InventoryService`, and `havingValue = "none"` on `NoopInventoryService`.

Add to `application.yml`:

```yaml
inventory:
  mode: ${INVENTORY_MODE:local}
  conflict-policy: ${INVENTORY_CONFLICT_POLICY:PHYSICAL_PRIORITY}
```

- [ ] **Step 4: Switch consumers to the port**

Change `OrderService.inventory` and `ReleaseInventoryHandler`/`ConsumeInventoryHandler` to `InventoryPort`.

In `OrderService.insertAndReserve`, call `reserve` only when the effective terminal policy's `inventory-mode` is `LOCAL`, `orderLineMode == SKU_LINES`, and `inventory.enabled()`. Web/H5/API orders and all amount-only orders skip reservation under the shipped policy.

- [ ] **Step 5: Run the affected tests**

Run: `./mvnw -pl payment-service -Dtest=NoopInventoryServiceTest,OrderServiceTest,PaymentPipelineTest,InventoryServiceTest test`
Expected: PASS after updating `InventoryServiceTest` to the new result type.

- [ ] **Step 6: Commit**

```bash
git add payment-service/src/main/java/com/resilientpay/payment/service/InventoryPort.java \
  payment-service/src/main/java/com/resilientpay/payment/service/NoopInventoryService.java \
  payment-service/src/main/java/com/resilientpay/payment/service/InventoryReservationResult.java \
  payment-service/src/main/java/com/resilientpay/payment/service/InventoryService.java \
  payment-service/src/main/java/com/resilientpay/payment/config/InventoryProperties.java \
  payment-service/src/main/java/com/resilientpay/payment/service/OrderService.java \
  payment-service/src/main/java/com/resilientpay/payment/service/PaymentActionHandlers.java \
  payment-service/src/main/resources/application.yml \
  payment-service/src/test/java/com/resilientpay/payment/service/NoopInventoryServiceTest.java \
  payment-service/src/test/java/com/resilientpay/payment/service/OrderServiceTest.java \
  payment-service/src/test/java/com/resilientpay/payment/service/PaymentPipelineTest.java
git commit -m "feat: make inventory an optional port with a no-op mode"
```

---

### Task 6: Add optional SKU line items to gateway initiation

**Files:**
- Create: `channel-spi/src/main/java/com/resilientpay/payment/gateway/GatewayLineItem.java`
- Modify: `channel-spi/src/main/java/com/resilientpay/payment/gateway/InitiatePaymentCommand.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/service/OrderService.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/gateway/FakePaymentGateway.java` (test accessor)
- Test: `payment-service/src/test/java/com/resilientpay/payment/service/OrderServiceTest.java`
- Test: `payment-service/src/test/java/com/resilientpay/payment/gateway/GatewayTest.java`

**Interfaces:**
- Produces: `GatewayLineItem(String sku, String name, int qty, long unitPriceMinor)`
- Produces: `InitiatePaymentCommand.lineItems()`
- Consumes: persisted `t_order_item` rows

- [ ] **Step 1: Write the failing line-item test**

Add to `OrderServiceTest`:

```java
@Test
void p0_1_initiationCommandCarriesThePersistedSkuLines() {
    var order = orders.create(
            webCommand(orderNo, List.of(new ItemCommand("SKU-1", 2), new ItemCommand("SKU-2", 1))));

    var command = gateway.lastInitiationCommand();
    assertThat(command.lineItems()).hasSize(2);
    assertThat(command.lineItems())
            .extracting(GatewayLineItem::sku, GatewayLineItem::qty)
            .containsExactly(tuple("SKU-1", 2), tuple("SKU-2", 1));
}

@Test
void p0_1_amountOnlyInitiationCommandSendsNoSkuLines() {
    orders.create(amountOnlyWebCommand(orderNo, 500L, "platform order"));

    assertThat(gateway.lastInitiationCommand().lineItems()).isEmpty();
}
```

Add `lastInitiationCommand()` to `FakePaymentGateway`.

- [ ] **Step 2: Run the test to verify it fails**

Run: `./mvnw -pl payment-service -Dtest=OrderServiceTest#p0_1_initiationCommandCarriesThePersistedSkuLines test`
Expected: FAIL because `InitiatePaymentCommand` has no line items.

- [ ] **Step 3: Extend the SPI**

Create `GatewayLineItem` and add `List<GatewayLineItem> lineItems` to `InitiatePaymentCommand`. Add the three-argument compatibility constructor that passes `List.of()`.

In `OrderService.paymentDetails`, build the line items from the persisted order items. Load them through the existing transactional snapshot path (`loadSnapshot(orderNo).items()`) rather than touching a possibly-detached entity's lazy collection:

```java
List<GatewayLineItem> lineItems = order.getOrderLineMode() == OrderLineMode.AMOUNT_ONLY
        ? List.of()
        : loadSnapshot(orderNo).items().stream()
                .map(item -> new GatewayLineItem(
                        item.sku(), null, item.qty(), item.unitPriceMinor()))
                .toList();
```

The synthetic `__ORDER__` item is an internal allocation row; it must not be sent as a gateway line item.

Pass the list to `InitiatePaymentCommand`.

- [ ] **Step 4: Run the affected tests**

Run: `./mvnw -pl payment-service -Dtest=OrderServiceTest,GatewayTest,PaymentGatewayRouterTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add channel-spi/src/main/java/com/resilientpay/payment/gateway/GatewayLineItem.java \
  channel-spi/src/main/java/com/resilientpay/payment/gateway/InitiatePaymentCommand.java \
  payment-service/src/main/java/com/resilientpay/payment/service/OrderService.java \
  payment-service/src/main/java/com/resilientpay/payment/gateway/FakePaymentGateway.java \
  payment-service/src/test/java/com/resilientpay/payment/service/OrderServiceTest.java \
  payment-service/src/test/java/com/resilientpay/payment/gateway/GatewayTest.java
git commit -m "feat: pass optional SKU line items to the gateway"
```

---

### Task 7: Update API docs and run full verification

**Files:**
- Modify: `docs/api.md`
- Modify: `docs/openapi.yaml`
- Modify: `docs/invariants.md` (INV-3 merchant comparison and INV-7 basket scoping)
- Modify: `README.md`
- Modify: `scripts/e2e.sh` only if it needs a web/H5 smoke case
- Test: full suite

**Interfaces:**
- Consumes: Tasks 3, 3A, and 6 DTOs
- Produces: documentation matching the new contract

- [ ] **Step 1: Add the controller contract test**

Add to `PosOrderControllerTest`:

```java
@Test
void p0_1_createWebOrderWithoutRetailContextReturnsTerminalType() throws Exception {
    String orderNo = "W-1-" + UUID.randomUUID();

    mockMvc.perform(post("/api/v1/pos/orders")
                    .header("Authorization", "Bearer " + token("order:create"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""
                        {"orderNo":"%s","terminalType":"WEB","currency":"CNY",
                         "items":[{"sku":"SKU-1","qty":1}]}
                        """.formatted(orderNo)))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.terminalType").value("WEB"))
            .andExpect(jsonPath("$.orderLineMode").value("SKU_LINES"))
            .andExpect(jsonPath("$.orderNo").value(orderNo));
}

@Test
void p0_1_createAmountOnlyH5OrderReturnsAmountAndSyntheticMode() throws Exception {
    String orderNo = "H-1-" + UUID.randomUUID();

    mockMvc.perform(post("/api/v1/pos/orders")
                    .header("Authorization", "Bearer " + token("order:create"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""
                        {"orderNo":"%s","terminalType":"H5","orderLineMode":"AMOUNT_ONLY",
                         "currency":"CNY","amountMinor":12345,"description":"platform order"}
                        """.formatted(orderNo)))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.terminalType").value("H5"))
            .andExpect(jsonPath("$.orderLineMode").value("AMOUNT_ONLY"))
            .andExpect(jsonPath("$.amount.amountMinor").value(12345));
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `./mvnw -pl payment-service -Dtest=PosOrderControllerTest#p0_1_createWebOrderWithoutRetailContextReturnsTerminalType test`
Expected: FAIL until the DTO and response field are wired.

- [ ] **Step 3: Update docs**

- `docs/api.md`: document `terminalType`, `orderLineMode`, `amountMinor`, `description`, optional retail context for WEB/H5/API, POS requirements, and the optional gateway line items (as an SPI note).
- `docs/openapi.yaml`: add `terminalType`, `orderLineMode`, `amountMinor`, and `description`; make retail fields optional; document the 400 cases for POS missing context, POS amount-only, and both/neither line inputs.
- `docs/invariants.md`: clarify that INV-3's callback merchant is the channel merchant, and INV-7's active basket key is scoped by `merchant_id` and `store_id`.
- `README.md`: describe terminal types, SKU versus amount-only lines, tenant versus channel merchant, and optional inventory.

- [ ] **Step 4: Run the full suite and E2E**

Run: `./mvnw verify`
Expected: all tests pass.

Run:

```bash
docker compose up -d
./mvnw spring-boot:run -pl payment-service -Dspring-boot.run.profiles=demo &
./scripts/e2e.sh
```

Expected: `E2E PASS`.

- [ ] **Step 5: Commit**

```bash
git add docs/api.md docs/openapi.yaml docs/invariants.md README.md scripts/e2e.sh \
  payment-service/src/test/java/com/resilientpay/payment/web/PosOrderControllerTest.java
git commit -m "docs: document terminal context, order line modes, and tenant merchant split"
```

---

## 7. Acceptance criteria

> 🔴 **MUST READ — decision owner.** This is the definition of "done" for Phase 1.

- [ ] `./mvnw verify` is green.
- [ ] The V3 migration applies cleanly to an existing database and to an empty database.
- [ ] Existing POS clients see no breaking change: same request shape, same response fields, same state transitions.
- [ ] Terminal rules come from `orders.terminal-policies` configuration; no `OrderService` branch hardcodes `terminalType == POS`.
- [ ] A credential bound to `POS` cannot send `terminalType=WEB` to bypass inventory or SKU rules.
- [ ] POS orders still require store/terminal/basket and SKU items, and reserve local inventory under the default policy.
- [ ] WEB/H5/API orders create with SKU lines and no retail context, and create no local inventory reservation.
- [ ] WEB/H5/API orders create with `amountMinor` and no SKU lines, producing one `__ORDER__` allocation item.
- [ ] Amount-only orders can be fully refunded through the synthetic item.
- [ ] POS rejects an amount-only order.
- [ ] `terminalType` and `orderLineMode` are persisted and returned.
- [ ] The active basket guard is scoped by `(merchant_id, store_id, basket_id)`.
- [ ] Callback merchant validation compares against `channel_merchant_id`.
- [ ] `inventory.mode=none` works without inventory tables, and PAY_FAILED/refund transitions still succeed.
- [ ] Optional gateway line items reach the adapter; existing three-argument adapters still compile.
- [ ] `scripts/e2e.sh` still passes.
- [ ] `docs/api.md`, `docs/openapi.yaml`, `docs/invariants.md`, and `README.md` describe the new terminal and merchant model.
- [ ] No production code path assumes a POS store/terminal/basket for a WEB/H5/API order.

## 8. Risks and mitigations

> ⚪ **DETAIL — implementation reference.** Review this if you want to know what can go wrong during the rollout.

| Risk | Mitigation |
| --- | --- |
| Existing rows use the acquiring merchant as the tenant | Backfill `channel_merchant_id = merchant_id`; confirm token merchant ids match before enabling visibility checks |
| Generated-column rebuild locks `t_order` | Schedule a maintenance window; use the expand/contract appendix for zero downtime |
| Web/H5 orders with null retail context break code that assumes non-null | Make visibility, audit, and response mapping null-safe; add WEB/H5 tests |
| POS request without `terminalType` changes behavior | Default to `POS`; keep the existing required-field checks for POS |
| A client spoofs `terminalType` to bypass inventory or SKU rules | Bind the terminal type to the credential; reject a conflicting request value with 403; test the POS→WEB spoof |
| Terminal policy misconfiguration disables POS inventory | Validate the policy at startup; log the effective policy; keep the shipped defaults in `application.yml` |
| No-op inventory hides a misconfiguration | Log a startup warning when `inventory.mode=none`; expose it in the health endpoint in P1-4 |
| Existing adapters break on the SPI change | Keep the three-argument `InitiatePaymentCommand` constructor; line items are optional |
| Amount-only orders cannot be partially refunded in Phase 1 | The synthetic item supports full refunds; partial amount refunds are explicitly P0-5 |
| Rollback after web/H5 traffic | Rollback is safe only before non-POS null context is written; otherwise deploy a forward fix or restore the backup |

## 9. Out of scope for this plan

> ⚪ **DETAIL — boundary statement.** Listed so the plan is not mistaken for the full platform roadmap.

- Partial amount refunds for amount-only orders (P0-5). Phase 1 supports full refunds through the synthetic item.
- Real channel adapters and vendor SDKs.
- Merchant outbound notifications (P0-3; only if external merchant callbacks are required).
- Refund `Idempotency-Key` and the amount-based partial refund API (P0-5).
- Adapter conformance kit and capability declaration (P0-4).
- Multi-instance outbox claiming, Redis rate limiting, per-merchant credentials, core module extraction, observability, settlement/chargeback, and multi-currency (P1).
- Test and documentation hardening beyond the Phase 1 acceptance criteria (P2).
