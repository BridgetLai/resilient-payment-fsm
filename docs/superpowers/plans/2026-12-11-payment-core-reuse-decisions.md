# Payment Core Reuse — Decision Summary

**Status:** Proposed
**Date:** 2026-12-11
**Audience:** Decision owner / product owner
**Formal spec:** [`docs/superpowers/specs/2026-12-13-multi-terminal-order-design.md`](../specs/2026-12-13-multi-terminal-order-design.md)
**Companion:** [`2026-12-11-payment-core-reuse-execution-plan.md`](2026-12-11-payment-core-reuse-execution-plan.md)

> This is the one-page decision summary. The formal design spec is the source of truth; the
> execution plan contains the SQL, migration runbook, and task-level TDD steps. Read this document
> for the decisions, and open the other two only when you need the design detail or the execution
> steps.

## Reading legend

- 🔴 **MUST READ** — a decision that changes scope, data contracts, or compatibility. Review before approving Phase 1.
- ⚪ **DETAIL** — implementation reference. Skip unless you are executing or reviewing code.

Only the six 🔴 sections below need your review. Each is at most half a page.

---

## 🔴 Decision 1 — Priority and scope

**Decision.** Phase 1 is limited to **P0-1 (multi-terminal order context, SKU or amount-only lines, optional inventory, gateway line items)** and **P0-2 (tenant/channel-merchant separation, scoped basket)**.

- **POS always uses SKU lines.** POS requires store/terminal/basket and local inventory.
- **WEB/H5/API may use SKU lines or amount-only lines.** Amount-only is for clients that do not have product lines.
- **Amount-only orders keep full-refund behaviour.** They create one synthetic allocation item (`__ORDER__`, qty 1, amount) so the existing refund invariants hold.
- **Partial amount refunds are deferred to P0-5.** Phase 1 supports full refunds for amount-only orders; item-level partial refunds remain available for SKU orders.
- **Inventory becomes optional and policy-driven.** The terminal policy decides whether an order calls the local inventory port; the global `inventory.mode` selects the local or no-op implementation. POS uses local stock; WEB/H5/API do not by default.
- **Gateway line items become optional.** The SPI gains an optional line-item list so JD Pay can receive SKU details when they exist.
- **Deferred:** merchant outbound callbacks (P0-3; only if external merchant callbacks are required), refund `Idempotency-Key` and amount-based partial refund (P0-5), adapter conformance kit (P0-4), and all P1/P2 work.
- Real payment-gateway integration is **not** a gap. `channel-spi` is the deliberate seam.

**Why.** POS, web, and H5 all create orders, but not all of them have SKU lines. The payment FSM is already complete; the reuse blockers are the POS-only order context, the tenant/acquirer conflation, and the missing optional inventory and line-item seams.

**Impact if approved.** Phase 1 changes the order schema and creation API in a backward-compatible way; existing POS clients see no breaking change.

**Detail:** [§2.1 Priority table](2026-12-11-payment-core-reuse-execution-plan.md#21-priority-table)

---

## 🔴 Decision 2 — Execution order and gates

**Decision.** Execute in this order, with a hard gate between phases:

| Phase | Work | Gate |
| --- | --- | --- |
| 1 | P0-1 + P0-2 | Migration verified; POS SKU, WEB/H5 SKU, and WEB/H5 amount-only tests green; `./mvnw verify` green |
| 2 | P0-4 adapter conformance kit, template, capability declaration | A stub third-party adapter onboards without core changes |
| 3 | P0-5 refund idempotency and amount-based partial refund; P0-3 only if external merchant callbacks are confirmed | A merchant can retry a refund safely and partially refund an amount-only order |
| 4 | P1 by deployment shape | Multi-instance safety first if horizontally scaled; core extraction first if sold as a platform |
| 5 | P2 hardening | Docs and operational runbooks complete |

**Why.** P0-4 makes “new channel can plug in” testable; P0-5 makes refunds safe for a platform API. Starting them before the terminal context and merchant split are stable would force rework.

**Impact if approved.** No parallel phase work; each phase ends with a passing gate.

**Detail:** [§2.2 Execution order and gates](2026-12-11-payment-core-reuse-execution-plan.md#22-execution-order-and-gates)

---

## 🔴 Decision 3 — Identifier and merchant model

**Decision.** Keep the business-system **`orderNo` globally unique**; do **not** introduce a separate `paymentRef`.

- `orderNo` remains the gateway idempotency key and the callback correlation key.
- Add **`channel_merchant_id`** (the acquiring-channel merchant account) as a separate field from **`merchant_id`** (the platform tenant).
- `merchant_id` comes from the authenticated principal; `channel_merchant_id` comes from channel configuration.
- Callback validation compares the callback merchant to `channel_merchant_id`, not to the tenant.
- The active basket guard is scoped by `(merchant_id, store_id, basket_id)` when a basket is present.
- The unique index is for idempotency and data integrity; it is **not** used as a lock. Order locking remains the Redis lock keyed by order id.

**Why.** You confirmed the business system guarantees `orderNo` is globally unique across merchants. That removes the need for a second identifier. The remaining real problem is that the current `merchant_id` column holds the acquiring-channel merchant, so it cannot also serve as the tenant.

**Impact if approved.** V3 is smaller: add `channel_merchant_id`, `terminal_type`, `order_line_mode`, and `description`, backfill, make retail context nullable, and rebuild the basket guard. Gateway calls, outbox payloads, and webhook identifiers do not change.

**Detail:** [§3.1 Identifiers and ownership](2026-12-11-payment-core-reuse-execution-plan.md#31-identifiers-and-ownership)

---

## 🔴 Decision 4 — Terminal context and order lines

**Decision.** POS always has SKU lines. WEB/H5/API may have SKU lines or amount-only lines.

| Terminal type | Line mode | Store / terminal / basket | Inventory |
| --- | --- | --- | --- |
| `POS` | `SKU_LINES` only | Required | Local store pool |
| `WEB` | `SKU_LINES` or `AMOUNT_ONLY` | Optional | No local reservation by default |
| `H5` | `SKU_LINES` or `AMOUNT_ONLY` | Optional | No local reservation by default |
| `API` | `SKU_LINES` or `AMOUNT_ONLY` | Optional | No local reservation by default |

- These rules are **server-side policy**, not hardcoded `if (terminalType == POS)`. A `TerminalPolicy` configuration defines allowed line modes, inventory mode, and required retail context per terminal type.
- `terminalType` is taken from the authenticated credential when the token carries it; a request value must match the credential. If the token has no terminal type, the request may select one only from the configured `allowed-terminal-types`.
- Legacy requests without a terminal type use `orders.default-terminal-type: POS`.
- `orderLineMode` is optional; when omitted, it is inferred from the request (`items` → `SKU_LINES`, `amountMinor` → `AMOUNT_ONLY`) and must be allowed by the terminal policy.
- SKU mode requires `items`; price comes from the server-side `PriceCatalog`.
- Amount-only mode requires `amountMinor` and accepts an optional `description`; it does not call `PriceCatalog` and does not reserve inventory.
- Amount-only mode creates one synthetic allocation item: `sku = "__ORDER__"`, `qty = 1`, `unitPriceMinor = amountMinor`. This preserves paid-amount allocation and full-refund behaviour.
- The gateway SPI gains an optional `lineItems` list: SKU orders send their lines; amount-only orders send an empty list.
- Partial amount refunds for amount-only orders are **P0-5**, not Phase 1.

**Why.** POS web/H5 all need payment, but only some clients have SKU lines. The synthetic allocation item keeps the existing FSM and refund invariants unchanged while amount-only support is added.

**Impact if approved.** POS requests are unchanged. WEB/H5 clients choose SKU or amount-only per request; amount-only orders expose one synthetic line until P0-5 adds an order-level refund view.

**Detail:** [§3.2 Terminal context and order lines](2026-12-11-payment-core-reuse-execution-plan.md#32-terminal-context-and-order-lines) and [§3.3 Inventory as a port](2026-12-11-payment-core-reuse-execution-plan.md#33-inventory-as-a-port)

---

## 🔴 Decision 5 — API compatibility

**Decision.** Existing POS clients see no breaking change; web/H5 amount-only is additive.

- Create-order request: `terminalType` and `orderLineMode` are optional; `storeId`, `terminalId`, and `basketId` become optional at the DTO level and are validated against the selected terminal policy.
- A request `terminalType` that conflicts with the credential's terminal type is rejected with 403; it cannot be used to bypass POS inventory or SKU rules.
- `items` and `amountMinor` are mutually exclusive: exactly one must be present.
- The terminal policy decides whether `SKU_LINES`, `AMOUNT_ONLY`, or both are allowed; `POS` allows only `SKU_LINES`.
- Response: add `terminalType` and `orderLineMode`; existing fields keep their names and meaning.
- Gateway SPI: add optional `lineItems`; existing adapters compile through a compatibility constructor and may ignore it.
- Webhook paths and payloads are unchanged; `orderNo` remains globally unique.
- Internal status-check keeps its path and does not need a `merchantId` disambiguator, because `orderNo` is globally unique.
- Error rules: unknown order → 404; duplicate `orderNo` with different content → 409; POS missing store/terminal/basket or SKU items → 400; amount-only with items → 400; SKU mode without items → 400.

**Why.** The POS integration and the webhook contract must not break while the platform learns to accept web/H5 clients.

**Impact if approved.** No client-side change is required for POS. Web/H5 clients opt in by sending `terminalType` and either `items` or `amountMinor`.

**Detail:** [§3.5 API compatibility strategy](2026-12-11-payment-core-reuse-execution-plan.md#35-api-compatibility-strategy)

---

## 🔴 Decision 6 — Definition of done

Phase 1 is done when all of these are true:

- [ ] `./mvnw verify` is green.
- [ ] V3 applies cleanly to an existing database and an empty database.
- [ ] Existing POS clients see the same request shape, response fields, and state transitions.
- [ ] Terminal rules come from `TerminalPolicy` configuration, not hardcoded branches.
- [ ] A request cannot spoof `terminalType` to bypass POS inventory or SKU rules.
- [ ] POS orders require store/terminal/basket and SKU items, and reserve local inventory.
- [ ] WEB/H5 SKU orders create without retail context when none is supplied, and persist their SKU lines.
- [ ] WEB/H5 amount-only orders create with `amountMinor`, create one `__ORDER__` allocation item, and skip `PriceCatalog` and inventory.
- [ ] Amount-only orders can be fully refunded through the synthetic item.
- [ ] `terminalType` and `orderLineMode` are persisted and returned.
- [ ] The active basket guard is scoped by `merchant_id + store_id + basket_id`.
- [ ] Callback merchant validation compares against `channel_merchant_id`.
- [ ] `inventory.mode=none` works without inventory tables; POS still reserves locally.
- [ ] Optional gateway line items reach the adapter for SKU orders; amount-only sends an empty list.
- [ ] `scripts/e2e.sh` passes.
- [ ] `docs/api.md`, `docs/openapi.yaml`, `docs/invariants.md`, and `README.md` are updated.

**Why.** This is the gate that prevents Phase 2 from building on an unstable contract.

**Detail:** [§7 Acceptance criteria](2026-12-11-payment-core-reuse-execution-plan.md#7-acceptance-criteria)

---

## ⚪ What you can skip

The execution plan contains these; none needs your review for the scope decision:

- **§4 Schema changes** — full V3 DDL. For approval, the only relevant facts are: add `channel_merchant_id`, `terminal_type`, `order_line_mode`, and `description`, backfill, make retail context nullable, rebuild the basket guard.
- **§5 Migration runbook** — pre-flight SQL, verification queries, rollback script. Approve only the maintenance window and the rollback rule: rollback is safe only before web/H5 orders or non-POS context is written.
- **§6 Implementation plan** — TDD tasks with file lists and test names. This is for the engineer.
- **§8 Risks and mitigations** — read only if you want the rollout failure modes.
- **§9 Out of scope** — boundary statement.

## Approval checklist

- [ ] Decision 1 — scope and priority approved
- [ ] Decision 2 — execution order and gates approved
- [ ] Decision 3 — global `orderNo`, tenant/channel-merchant split approved
- [ ] Decision 4 — terminal types, SKU/amount-only lines, optional inventory approved
- [ ] Decision 5 — API compatibility rules approved
- [ ] Decision 6 — Phase 1 definition of done approved
