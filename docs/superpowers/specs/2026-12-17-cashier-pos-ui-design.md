# Design: Demo Cashier POS UI for Full-Chain Verification

Status: proposed
Date: 2026-12-17
Related: [api.md](../../api.md), [invariants.md](../../invariants.md),
[2026-12-13 multi-terminal design](2026-12-13-multi-terminal-order-design.md)

## 1. Intent

Provide a cashier-facing browser page so a reviewer can verify the payment lifecycle from a
realistic POS flow instead of curl or Swagger: create an order, show the payment code, wait for
payment, cancel before payment, issue a refund, and inspect the gateway/audit outbox rows written
by the business actions.

The page is for the `demo` Spring profile only. Production behavior, API contracts, FSM rules,
and refund invariants remain unchanged.

## 2. Goals, non-goals, anti-goals

### Goals

- Open `/cashier.html` with the demo application and enter a store/terminal session without
  needing to paste a token or call internal endpoints manually.
- Create a POS SKU order, display the amount, payment code/QR, countdown, and live order status.
- Cancel an unpaid order from the page.
- Simulate payment success/failure so the order moves through the real callback service path.
- After payment, initiate an item refund and simulate refund settlement/failure.
- Display a demo-only trace panel for the current order: gateway outbox (`t_gateway_outbox`),
  audit outbox (`t_audit_outbox`), materialized audit rows (`t_audit_log`), and stored callbacks
  (`t_webhook_callback`).
- Work offline (no CDN or external frontend build) and use the existing REST APIs for normal
  POS actions.

### Non-goals

- Production POS authentication/login, real payment-provider pages, or real QR payment.
- A full cashier back-office (product catalogue management, shifts, receipts, reporting).
- Refund manual-resolution UI (still available through existing APIs).
- Changing the order FSM, refund guards, outbox semantics, or existing endpoint behavior.

### Anti-goals

- Exposing demo endpoints, demo tokens, or webhook secrets outside the `demo` profile.
- Writing order/refund/outbox tables directly from the page or bypassing `PaymentService` /
  `RefundService` / `PaymentPipeline`.
- Requiring Node/npm or a second process to run the page.

## 3. Constraints

- Java 21, Spring Boot 3.3.5, static resources under `payment-service/src/main/resources/static`.
- Existing APIs: `POST /api/v1/pos/orders`, `GET /api/v1/orders/{orderNo}`,
  `POST /api/v1/pos/orders/{orderNo}/cancel`,
  `POST /api/v1/pos/orders/{orderNo}/items/{itemId}/refunds`.
- POS token binding: store and terminal must match the session token.
- Demo endpoints must exist only when the `demo` profile is active.
- The fake gateway returns `fake://pay/<orderNo>`; the QR encodes that string and is a visual
  placeholder, not a real payable link.

## 4. Approaches

| Option | Trade-off |
| --- | --- |
| A. Static page served by `payment-service` with demo-only bootstrap endpoints | One process/build, offline, no new toolchain; vanilla HTML/CSS/JS |
| B. Separate React/Vite SPA | Richer component structure, but adds Node/npm, dev server, CORS, build and deployment |
| C. Swagger/curl only | No cashier-facing flow; rejected by requirement |

Chosen: **A**.

## 5. Design

### 5.1 Page and static assets

- `static/cashier.html`, `static/cashier.css`, `static/cashier.js` (plus a small bundled
  MIT-licensed QR encoder script). No CDN and no build step.
- Opened at `http://localhost:8080/cashier.html`.
- If the demo bootstrap endpoints return 404 (non-demo profile), the page shows a notice that the
  cashier page requires the `demo` profile.

### 5.2 Cashier flow

1. **Session**: enter store and terminal (demo defaults, e.g. `S001` / `T01`) and click
   "Enter cashier". The page calls `POST /api/v1/demo/cashier/session`, receives a POS bearer
   token, and keeps it in memory. The endpoint also seeds the demo store pool for `SKU-1`,
   `SKU-2`, and `SKU-3` when those rows are absent so the first order does not need a manual
   internal API call.
2. **Create order**: build one or more product lines (SKU and quantity; add/remove rows), click
   "Charge". The page calls `POST /api/v1/pos/orders` with all lines, a unique `orderNo`, and
   `basketId`. The response shows the amount, `orderNo`, QR rendered from `payment.qrCode`, and
   `expiresAt` countdown. Multi-line orders create one order item and refundable balance per
   line.
3. **Poll status**: poll `GET /api/v1/orders/{orderNo}` (about once per second) and update the
   status, paid amount, items, and refunds.
4. **Unpaid actions**: "取消订单" calls the existing cancel endpoint.
5. **Demo payment controls**: "模拟顾客支付成功" and "模拟支付失败" call demo-only endpoints that
   feed a normalized callback through the same service path as the webhook controller (callback
   row stored, `PaymentService` invoked, outcome recorded). The browser never receives the
   webhook secret.
6. **Refund**: once the order is `PAID` or `PARTIAL_REFUNDED`, each item shows its refundable
   quantity. The cashier selects quantity and click "退款" to call the existing item-refund
   endpoint. The page shows the new refund row and `REFUNDING` status.
7. **Demo refund controls**: "模拟退款成功" and "模拟退款失败" call demo-only endpoints using the
   order's latest `IN_FLIGHT` refund (or a supplied `refundId`). Success uses the refund amount and
   the order's `channelMerchantId`; failure uses a configurable failure kind. State changes use
   `RefundService.onRefundCallback` so the normal FSM, refund row, audit, and outbox rules apply.
8. **Trace panel**: continuously fetch
   `GET /api/v1/demo/cashier/orders/{orderNo}/trace` and render the order's outbox/audit rows.

### 5.3 Demo-only endpoints

All endpoints are mapped under `/api/v1/demo/cashier/`, implemented by a `@Profile("demo")`
controller, and require no bearer token from the browser. `AuthInterceptor` skips the bearer check
for this exact prefix only when the `demo` profile is active; outside `demo` the endpoints do not
exist and normal auth applies.

| Method | Path | Purpose |
| --- | --- | --- |
| `POST` | `/api/v1/demo/cashier/session` | Issue a POS token for `{storeId, terminalId}` and seed demo inventory (`SKU-1`, `SKU-2`, `SKU-3`, 1000 units each) if absent |
| `POST` | `/api/v1/demo/cashier/orders/{orderNo}/pay-success` | Simulate a verified `PAY_SUCCESS` callback |
| `POST` | `/api/v1/demo/cashier/orders/{orderNo}/pay-failed` | Simulate a verified `PAY_FAILED` callback |
| `POST` | `/api/v1/demo/cashier/orders/{orderNo}/refund-success` | Simulate a verified `REFUND_CALLBACK_SUCCESS` for `{refundId}` |
| `POST` | `/api/v1/demo/cashier/orders/{orderNo}/refund-failed` | Simulate a verified failed refund callback for `{refundId, failureKind}` |
| `POST` | `/api/v1/demo/cashier/orders/{orderNo}/callbacks` | Simulate any verified callback with optional `merchantId`, `channelTxId`, `amountMinor`, `refundId`, `failureCode`, or `failureKind` overrides for out-of-order and tampered callback scenarios |
| `GET` | `/api/v1/demo/cashier/orders/{orderNo}/trace` | Read-only view of gateway outbox, audit outbox, audit log, and callbacks for the order |

Rules for the simulation endpoints:

- They resolve the order by `orderNo` and use its stored `channelMerchantId`, `channelTxId`,
  amount, and refund row facts; the browser cannot forge amounts or merchants.
- They store a callback row and evaluate the event through `PaymentService` or `RefundService`,
  preserving callback persistence and outbox/audit behavior.
- They are idempotent by generated event id per click; repeated clicks follow existing duplicate
  handling.

### 5.4 Trace panel data

The trace endpoint resolves `orderNo` to `order.id` and returns:

- **Gateway outbox**: `task_type`, `status`, `retry_count`, `payload`, `last_error`,
  `created_at`, `updated_at` for rows with `aggregate_type='ORDER'` and `aggregate_id=orderId`.
- **Audit outbox**: `event_type`, `status`, `retry_count`, `payload`, `created_at`, `updated_at`
  for rows with `aggregate_type='ORDER'` and `aggregate_id=orderId`.
- **Audit log**: `event`, `from_state`, `to_state`, `outcome`, `actor`, `created_at`.
- **Callbacks**: `callback_id`, `event_type`, `processing_outcome`, `received_at`.

Statuses can move from `PENDING` to `SENT` quickly because after-commit dispatch is
asynchronous; the panel shows the current values, and direct SQL remains available for a static
snapshot. The endpoint is read-only and exposes no credentials or webhook secrets.

## 6. Full-chain verification matrix

| Step | UI action | Expected visible result |
| --- | --- | --- |
| 1 | Enter cashier session | Demo token obtained; `SKU-1`/`SKU-2`/`SKU-3` inventories seeded |
| 2 | Create order | Order `PAYING`, QR/amount shown, `orderNo` visible |
| 3 | Simulate payment success | Order `PAID`; audit outbox/log rows appear; callback `PROCESSED` |
| 4 | Initiate item refund | Order `REFUNDING`; refund row `IN_FLIGHT`; gateway outbox `REFUND` row appears and reaches `SENT`; audit outbox/log rows appear |
| 5 | Simulate refund success | Order `PARTIAL_REFUNDED` or `FULL_REFUNDED`; refund row `REFUND_SUCCESS`; additional audit rows |
| 6 | Simulate payment failure on another order | Order transitions to `PAY_FAILED` (or existing rejected/terminal behavior) and audit rows appear |
| 7 | Cancel unpaid order | Order `CLOSED`; audit rows appear |

Existing automated tests continue to cover the underlying invariants; new integration tests
cover the demo controller and auth behavior in `demo` and non-`demo` profiles.

## 7. Testing

- Controller/HTTP tests: session token issue and inventory seed; pay success/failed simulation
  updates order and writes callback/trace; refund success/failed simulation updates refund/order;
  trace returns outbox/audit rows; non-demo profile does not expose demo endpoints and web auth
  still rejects unauthenticated `/api/v1/demo/...` as appropriate.
- Static resource smoke test: `/cashier.html` is served.
- Manual browser run against `./mvnw spring-boot:run -pl payment-service
  -Dspring-boot.run.profiles=demo`, following the verification matrix above.
