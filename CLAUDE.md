# Project Instructions

## Global context

- The primary scenario is offline in-store checkout.
- One store runs multiple POS terminals.
- A store can run online and offline business at the same time; inventory is shared across both.

## Business boundaries

- **Omnichannel inventory.** Online and offline sales share the same inventory. The POS must not
  oversell stock promised to online orders, but it must not stop trading when the central
  inventory service is unavailable.
- **Offline-first conflict policy.** An in-store sale wins over an online hold. Record the
  shortfall and emit `ONLINE_ALLOCATION_SHORTFALL`; re-sourcing, substitution, and refunding the
  online order are outside this repository.
- **One local order, one gateway transaction.** A local merchant order number maps one-to-one to a
  gateway transaction id. The same local order number must never be submitted for payment twice.
  A payment submission while the order is `PAYING` is rejected; re-scanning the same QR reuses the
  same gateway transaction.
- **Callback matching.** The merchant order number and channel transaction id are one-to-one. A
  callback must match both. A mismatched pair is an invariant violation, not a business scenario:
  store it and alert, but do not process or refund it against the order. Cross-order duplicate
  charges are detected by `basketId` reconciliation.
- **No same-order retry.** Re-collection after a failed attempt closes the old order first and
  creates a new normal order with the same `basketId`. The old order remains terminal. The spec's
  `RETRY_PAYMENT` transition is not emitted by this gateway profile.
- **Terminal for payment is not immutable.** `CLOSED`, `EXPIRED`, and `FORCE_CLOSED` never accept
  a new payment, but a late `PAY_SUCCESS` or a reconciliation result can still move them to
  `ABNORMAL_REFUNDING`. `PAID` is settled, not terminal: refunds can follow. `FULL_REFUNDED` is the
  end of the order lifecycle.
- **Definitive payment failure stays `PAY_FAILED`.** It is never converted to `EXPIRED`. It
  releases the basket guard and inventory immediately; the system cleanup close runs asynchronously
  and only records `gateway_closed`. `EXPIRED` is reserved for timeout, lost callback, or an
  unknown gateway result.
- **Basket identity spans orders.** `basketId` identifies the physical shopping basket, not an
  order. After a failed or closed order, a new order for the same basket gets a new `orderNo` and
  reuses the same `basketId`; the old order stays terminal. The `basketId` never revives the old
  order.
- **No split payments.** One basket expects one successful payment. More than one `PAID` order for
  the same `basketId` is an anomaly, not a legitimate installment.
- **Gateway close-order API.** Always name the actor when saying "close the order":
  cashier manual close, manager force close, system cleanup close, or reconciliation close.
  `CLOSE_ORDER` is the system-initiated asynchronous cleanup used on `PAY_FAILED`, `CLOSED`,
  `EXPIRED`, and `FORCE_CLOSED`. A close response of "already paid" feeds `PAY_SUCCESS` through
  the normal pipeline and triggers an automatic refund of the actual paid amount; the processor
  must query the gateway for the real amount before refunding.
- **Scope.** Online-order fulfilment, re-sourcing, and refunds are out of scope. Only shortfall
  events and reconciliation data are produced.

The full specification remains `docs/spec.md`; implementation decisions are in
`docs/superpowers/specs/`.
