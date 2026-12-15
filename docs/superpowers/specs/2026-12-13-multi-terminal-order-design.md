# Design: Multi-Terminal Order Context and Tenant-Aware Identifiers

Status: proposed
Date: 2026-12-13
Related: [spec.md](../../spec.md), [state-machine.md](../../state-machine.md),
[invariants.md](../../invariants.md),
[2026-12-11 decision summary](../plans/2026-12-11-payment-core-reuse-decisions.md),
[2026-12-11 execution plan](../plans/2026-12-11-payment-core-reuse-execution-plan.md)

## 1. Intent

The platform serves several client types: POS, web, H5, and API integrations. The current order
model assumes every order comes from a POS terminal with a store, terminal, basket, SKU lines, and
a local inventory reservation. It also stores the acquiring-channel merchant in `merchant_id`, so
that column cannot serve as the platform tenant.

P0-1 and P0-2 remove those assumptions without changing the order FSM or the refund invariants.
The design keeps SKU order lines where the client has them, adds an amount-only path for clients
that do not, and makes terminal behaviour server-side configuration rather than hardcoded branches.

Success means:

- POS requests keep their existing behaviour and API shape.
- Web/H5/API orders can be created with or without retail context.
- Web/H5/API orders can use SKU lines or amount-only lines.
- `merchant_id` is the tenant; `channel_merchant_id` is the acquiring merchant.
- The active basket guard is scoped by tenant and store.
- Inventory is optional and policy-driven.
- A new channel can receive optional SKU line items through the SPI.
- No FSM state or refund invariant changes in Phase 1.

## 2. Goals, non-goals, anti-goals

### Goals

- Introduce `terminalType` (`POS`, `WEB`, `H5`, `API`) and a server-side `TerminalPolicy`.
- Keep SKU lines for POS; allow web/H5/API to choose SKU or amount-only.
- Keep `orderNo` globally unique across merchants; do not introduce a second gateway identifier.
- Separate tenant `merchant_id` from acquiring `channel_merchant_id`.
- Scope the active basket guard by `(merchant_id, store_id, basket_id)`.
- Add an optional `InventoryPort` with local and no-op implementations.
- Add optional `lineItems` to `InitiatePaymentCommand`.
- Keep the existing HTTP paths, response fields, and state transitions backward compatible.

### Non-goals

- Real payment-provider adapters or vendor SDKs.
- Merchant outbound callbacks (P0-3).
- Refund client idempotency keys and amount-based partial refunds (P0-5).
- Adapter conformance kit and capability declaration (P0-4).
- Multi-instance outbox claiming, distributed rate limiting, core module extraction, observability,
  settlement/chargeback, or multi-currency (P1/P2).
- Online-order fulfilment, re-sourcing, substitution, or online-order refunds (INV-9).

### Anti-goals

- Hardcoding `if (terminalType == POS)` in `OrderService`.
- Trusting a request `terminalType` without checking the authenticated credential.
- Reintroducing `paymentRef` or a composite order key when `orderNo` is already globally unique.
- Removing SKU lines from POS.
- Adding amount-only partial refunds in Phase 1.
- Changing FSM states or refund guards to accommodate terminal context.

## 3. Constraints

- Java 21, Spring Boot 3.3.5, MySQL 8.0, Redis 7, JPA, Flyway, JUnit 5, Testcontainers.
- Money is `long amountMinor` plus an ISO currency; database columns are `BIGINT`.
- `orderNo` is globally unique across merchants, as guaranteed by the business system.
- Existing API paths and JSON fields remain backward compatible; new fields are additive.
- Flyway owns the schema; `spring.jpa.hibernate.ddl-auto` stays `none`.
- `INV-1` … `INV-9` remain in force; `INV-7` is narrowed to a tenant/store-scoped basket guard.
- All committed text is English.

## 4. Approaches considered

### 4.1 Terminal rules

| Option | Trade-off |
| --- | --- |
| A. Hardcode POS rules in `OrderService` | Smallest diff; but web/H5/API behaviour is scattered, untestable as configuration, and easy to drift |
| B. Server-side `TerminalPolicy` configuration | Adds a config class and validation, but makes terminal behaviour explicit, testable, and changeable without code |
| C. Separate order services per terminal type | Duplicates order creation and refund allocation; rejected |

**Chosen: B.** The policy is data, not an `if` branch. The shipped defaults reproduce the existing
POS behaviour.

### 4.2 Identifier model

| Option | Trade-off |
| --- | --- |
| A. Keep global `orderNo` | Requires the business system to guarantee global uniqueness; no gateway or callback change |
| B. Add a platform-generated `paymentRef` | Removes the uniqueness dependency, but adds a second identifier and migration to gateway/outbox/webhook traffic |
| C. Composite `(merchant_id, order_no)` key | Correct for tenancy, but callbacks that carry only `orderNo` plus an acquiring merchant cannot resolve it without an extra reference |

**Chosen: A.** The business system guarantees global uniqueness. The tenant is still stored and
used for authorization and visibility; it is not used to make `orderNo` unique.

### 4.3 Amount-only orders

| Option | Trade-off |
| --- | --- |
| A. One synthetic allocation item (`__ORDER__`, qty 1, amount) | Reuses allocation and refund invariants; full refund works; partial amount refund is not expressible yet |
| B. Order-level refund model | Correct for partial amount refunds, but changes the FSM/refund model and is larger than Phase 1 |
| C. Reject amount-only orders | Simple, but web/H5 clients without SKU cannot use the platform |

**Chosen: A.** Partial amount refunds are deferred to P0-5.

## 5. Decisions

### 5.1 Identifiers and merchant ownership

| Field | Scope | Source | Used by |
| --- | --- | --- | --- |
| `t_order.id` | Internal | Database | Joins, locks, outbox aggregates |
| `order_no` | Globally unique | Business system | Gateway calls, webhook correlation, merchant API paths, audit |
| `merchant_id` | Tenant | Authenticated principal | Tenant scoping and visibility |
| `channel_merchant_id` | Per channel account | Channel configuration | Callback merchant validation, adapter configuration |
| `terminal_type` | Client type | Credential or request, default `POS` | Order validation, inventory policy, response |
| `order_line_mode` | SKU or amount-only | Request, inferred when omitted | Price source, allocation, gateway line items |
| `store_id`, `terminal_id` | Optional retail context | Request; required by POS policy | POS visibility and audit |
| `basket_id` | Optional retail context | Request; required by POS policy | Active basket guard |

Rules:

- `orderNo` is resolved globally. Merchant-facing services still enforce
  `principal.merchantId() == order.merchantId()`.
- Callback validation compares the callback merchant to `order.channelMerchantId()`, not to the
  tenant.
- The unique index on `order_no` is for idempotency and data integrity; it is not a lock.
- The active basket guard is scoped to `(merchant_id, store_id, basket_id)` and only applies when a
  basket id is present.

### 5.2 Terminal policy

The shipped policy is configuration, not code:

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

Resolution rules:

1. If the credential carries a terminal type, use it.
2. If the request also carries one and it differs, reject with 403.
3. If the credential has none, accept a request value only from the configured policies.
4. If neither is present, use `orders.default-terminal-type`.

The policy decides line modes, inventory use, and required retail context. `OrderService` does not
contain a `terminalType == POS` branch.

### 5.3 Order line modes

**SKU_LINES.** Requires `items`. Prices come from `PriceCatalog`; the client never supplies prices.
The order persists one `t_order_item` per SKU line. Partial refunds use these lines.

**AMOUNT_ONLY.** Requires a positive `amountMinor` and accepts an optional `description`. It does not
call `PriceCatalog` and does not reserve inventory. It creates one synthetic allocation item:

```text
sku = "__ORDER__", qty = 1, unitPriceMinor = amountMinor
```

The synthetic item participates in the existing paid-amount allocation and full-refund path. Phase 1
supports full refunds for amount-only orders. Partial amount refunds are P0-5.

`items` and `amountMinor` are mutually exclusive. The resolved `orderLineMode` must be in the
terminal policy's `allowed-line-modes`.

### 5.4 Inventory

`InventoryPort` has two implementations:

- `LocalInventoryService` (the current `InventoryService`), selected by `inventory.mode=local`.
- `NoopInventoryService`, selected by `inventory.mode=none`.

`inventory.mode` selects the implementation. The terminal policy's `inventory-mode` decides whether
an order calls it. Both must allow local stock for a reservation to happen. Amount-only orders never
reserve inventory.

### 5.5 Gateway line items

`InitiatePaymentCommand` gains an optional `List<GatewayLineItem> lineItems`:

```java
public record GatewayLineItem(String sku, String name, int qty, long unitPriceMinor) {}
```

- SKU orders send their persisted lines.
- Amount-only orders send an empty list; the synthetic item is an internal allocation row.
- The existing three-argument constructor remains, so existing adapters compile.
- A channel adapter may send the lines to the provider or ignore them.

### 5.6 API compatibility

| Surface | Change | Compatibility |
| --- | --- | --- |
| `POST /api/v1/pos/orders` | Add optional `terminalType`, `orderLineMode`, `amountMinor`, `description`; make retail context optional at the DTO level | Existing POS requests default to `POS`; the policy still requires their fields |
| `items` | Required for POS and `SKU_LINES`; mutually exclusive with `amountMinor` | Existing POS requests keep sending `items` |
| Responses | Add `terminalType` and `orderLineMode` | Additive fields |
| Merchant API paths | `orderNo` remains global; visibility uses `merchant_id` | Existing clients unchanged |
| Webhook paths | `orderNo` still identifies the order; merchant validation compares `channel_merchant_id` | Existing in-flight orders work after the backfill |
| Gateway SPI | Optional `lineItems`; three-argument constructor retained | Existing adapters compile and run |

Error rules:

- Request `terminalType` conflicts with the credential → 403.
- Line mode not allowed by the policy → 400.
- POS missing required retail context → 400.
- Both or neither of `items` / `amountMinor` → 400.
- `SKU_LINES` without `items`, or `AMOUNT_ONLY` without `amountMinor` → 400.
- Unknown order → 404; duplicate `orderNo` with different content → 409.

### 5.7 Basket guard

The generated `active_basket_key` changes from a global `basket_id` to:

```text
CONCAT(merchant_id, ':', store_id, ':', basket_id)
```

only when the order is `PAYING` or `AMOUNT_MISMATCH`, `basket_id` is present, and `store_id` is
present. Otherwise it is `NULL`. This allows the same basket id under different merchants or stores
while preserving the one-active-payment rule within a store.

### 5.8 Callback validation

Payment and refund callbacks resolve the order by global `order_no`, then validate the callback
merchant against `channel_merchant_id` and the channel transaction id against `channel_tx_id`.
A mismatch is stored, alerted, and never applied to the order.

## 6. Data model

V3 adds:

- `t_order.channel_merchant_id` (backfilled from `merchant_id`).
- `t_order.terminal_type` (default `POS`).
- `t_order.order_line_mode` (default `SKU_LINES`).
- `t_order.description` (nullable).
- Nullable `store_id`, `terminal_id`, `basket_id`.
- The tenant/store-scoped `active_basket_key` and its unique index.

`uk_order_no` is unchanged. There is no `payment_ref` and no `uk_merchant_order`.

`OrderSnapshot` gains `channelMerchantId`, `terminalType`, `orderLineMode`, and `description`.
`OrderEntity` and `OrderMapper` map them. The exact DDL and entity changes are in the execution
plan, §4.

## 7. Migration strategy

1. Back up `t_order` and `t_order_item`.
2. Confirm `order_no` is globally unique and token merchant ids match stored `merchant_id` values.
3. Apply V3 before the new application version.
4. Backfill `channel_merchant_id = merchant_id`; default `terminal_type = POS`,
   `order_line_mode = SKU_LINES`.
5. Rebuild the basket guard and verify no duplicate active keys.
6. Start the application, run the smoke checks.

Rollback is safe only before web/H5 orders or non-POS null context is written. The exact pre-flight,
verification, rollback, and expand/contract steps are in the execution plan, §5.

## 8. Test strategy

TDD slices, in order:

1. V3 schema, `TerminalType`, `OrderLineMode`, entity/snapshot mapping.
2. Tenant merchant vs channel merchant; callback validation.
3. Terminal policy resolution; POS request compatibility; terminal-type spoof rejection.
4. Amount-only creation; synthetic allocation item; full refund; no catalog/inventory.
5. Scoped basket guard; duplicate-payment detection scoped by tenant/store/basket.
6. Inventory port; local and no-op behaviour.
7. Gateway line items; SKU orders send lines, amount-only sends an empty list.
8. API docs, OpenAPI, e2e, full `./mvnw verify`.

The exact task steps, file lists, test names, and commands are in the execution plan, §6.

## 9. Acceptance criteria

- `./mvnw verify` is green.
- V3 applies cleanly to an existing and an empty database.
- Existing POS requests are unchanged.
- POS orders require store/terminal/basket and SKU items, and reserve local inventory under the
  default policy.
- WEB/H5/API orders create with or without retail context and with SKU or amount-only lines.
- Amount-only orders can be fully refunded through the synthetic item.
- A POS credential cannot spoof `terminalType=WEB` to bypass inventory or SKU rules.
- `terminalType` and `orderLineMode` are persisted and returned.
- The basket guard is scoped by `(merchant_id, store_id, basket_id)`.
- Callback merchant validation uses `channel_merchant_id`.
- `inventory.mode=none` works without inventory tables.
- Optional gateway line items reach the adapter; existing three-argument adapters still compile.
- `scripts/e2e.sh` passes.
- API docs, OpenAPI, invariants, and README describe the new model.

## 10. Risks and mitigations

| Risk | Mitigation |
| --- | --- |
| Existing rows use the acquiring merchant as the tenant | Backfill `channel_merchant_id = merchant_id`; confirm token merchant ids before enabling visibility checks |
| Generated-column rebuild locks `t_order` | Schedule a maintenance window; use the expand/contract appendix for zero downtime |
| Web/H5 orders with null retail context break non-null assumptions | Make visibility, audit, and response mapping null-safe; add WEB/H5 tests |
| A client spoofs `terminalType` | Bind the terminal type to the credential; reject conflicts with 403; test the POS→WEB spoof |
| Policy misconfiguration disables POS inventory | Validate the policy at startup; log the effective policy; keep shipped defaults |
| Existing adapters break on the SPI change | Keep the three-argument `InitiatePaymentCommand` constructor; line items are optional |
| Rollback after web/H5 traffic | Rollback is safe only before non-POS null context is written; otherwise deploy a forward fix or restore the backup |

## 11. What is left to the builder

- Implement the V3 migration and domain fields.
- Implement `OrderTerminalProperties`, credential binding, and policy resolution.
- Implement amount-only creation and the synthetic allocation item.
- Implement the inventory port and no-op mode.
- Implement optional gateway line items.
- Update API docs, OpenAPI, invariants, and README.
- Run the full suite and e2e.

The step-by-step TDD plan is in
[2026-12-11-payment-core-reuse-execution-plan.md](../plans/2026-12-11-payment-core-reuse-execution-plan.md).

## 12. References

- [spec.md](../../spec.md)
- [state-machine.md](../../state-machine.md)
- [invariants.md](../../invariants.md)
- [decision summary](../plans/2026-12-11-payment-core-reuse-decisions.md)
- [execution plan](../plans/2026-12-11-payment-core-reuse-execution-plan.md)
- [2026-12-02 implementation design](2026-12-02-resilient-payment-fsm-design.md)
