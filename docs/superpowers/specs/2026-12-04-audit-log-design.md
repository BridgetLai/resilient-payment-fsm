# Design: Audit Log and Audit Outbox

Status: proposed
Date: 2026-12-04
Related: [invariants.md](../../invariants.md), [spec.md](../../spec.md),
[state-machine.md](../../state-machine.md),
[2026-12-02 design](2026-12-02-resilient-payment-fsm-design.md)

## 1. Intent

Define what the business audit trail records, who uses it, how it is written, and how it is
materialised. Keep three concerns separate:

- **Business/financial audit** — who did what to an order or refund, why, with what approval, and
  with what outcome. Stored in `t_audit_log`.
- **Security audit** — signature failures, replay attempts, unauthenticated access, and other
  perimeter attacks. Sent to a security log/SIEM, not the business database.
- **Technical logs** — retries, locks, HTTP details, timings, and stack traces. Sent to
  application logs, metrics, and traces.

The audit trail is not a second copy of the order ledger and is not an input to reconciliation.
It explains and evidences business decisions around the records that reconciliation uses.

Success means:

- Every business decision that changes, refuses, or manually resolves money/order/refund state has
  exactly one audit record.
- Accepted changes write their audit intent atomically and materialise asynchronously.
- Rejected decisions survive the business rollback that follows them.
- A refund has its own audit timeline, queryable by `refund_id`.
- Security noise never enters the business database.
- The relay is idempotent, retryable, ordered per aggregate, and observable.

## 2. Scope and non-goals

In scope:

- `t_audit_log`, `t_audit_outbox`, and the `t_gateway_outbox` rename.
- Event catalog, payload schema, column mapping, transaction semantics, relay behaviour.
- Query patterns, retention, privacy, and the test plan.

Out of scope:

- A SIEM product, log shipping pipeline, or security analytics.
- A back-office UI.
- A data warehouse or long-term archive implementation.
- A CDC pipeline. CDC may replicate `t_audit_log` outward, but it is not a producer of business
  audit events.

## 3. Separation of audit streams

| Stream | User | Typical question | Storage | Volume |
| --- | --- | --- | --- | --- |
| Business/financial audit | Finance, operations, customer service, risk, internal audit | Who approved this refund? Why was this order force-closed? | `t_audit_log` | One row per business decision |
| Security audit | Security, risk | Who is brute-forcing signatures? Who is replaying callbacks? | SIEM/security log | High; rate-limit and sample |
| Technical logs | Engineering | Why did the gateway time out? Why did the lock conflict? | Application logs/metrics | Very high; short retention |
| Reconciliation data | Finance, operations | Does the gateway settlement match our orders and refunds? | Reconciliation tables/reports | One row per matched/unmatched item |

`t_audit_log` must never become the sink for high-volume security events. A signature-failure storm
belongs in the security stream; putting it in the payment database would exhaust storage and hide
the business decisions that finance and operations need.

## 4. Decisions

These decisions are normative.

- **D1.** `t_audit_log` is the business/financial audit trail. Reconciliation reads orders,
  refunds, and gateway statements, never `t_audit_log`.
- **D2.** A refund is a first-class audit aggregate: refund lifecycle events use
  `aggregate_type = 'REFUND'` and `aggregate_id = refund_id`. Order lifecycle events stay on
  `aggregate_type = 'ORDER'`. The two streams cross-reference each other by `orderNo` and
  `refundId`.
- **D3.** The accepted path writes `t_audit_outbox` in the same local transaction as the business
  change. The outbox row is the durable audit intent. If it cannot be written, the business
  transaction rolls back. Materialisation of `t_audit_log` happens asynchronously.
- **D4.** Rejected transitions, authenticated authorisation failures tied to an order, anomalous
  duplicate callbacks, and invariant violations write `t_audit_log` directly in a
  `REQUIRES_NEW` transaction, so they survive the business rollback. Audit failure is logged and
  counted but does not change the rejection outcome.
- **D5.** Signature failures, replay attempts, unauthenticated access, and similar perimeter
  events do not enter `t_audit_log`. They go to the security stream.
- **D6.** A routine, byte-identical duplicate callback is not a business audit event. It is
  already recorded in `t_webhook_callback` and counted by a metric. An anomalous duplicate
  (different TxID, different amount, or a callback after settlement) is audited and alerted.
- **D7.** The gateway task outbox table is renamed from `t_outbox_event` to `t_gateway_outbox`.
  The audit outbox is a separate table, `t_audit_outbox`, with its own consumer and retry policy.
- **D8.** The relay is the materialisation logic. The after-commit dispatcher and the scheduled
  sweeper are triggers that invoke the same relay; the sweeper is not a second implementation.
- **D9.** `event_id` is the idempotency key for delivery. `occurred_at` is the business decision
  time; `created_at` is the materialisation time. Timelines sort by `occurred_at`.
- **D10.** Audit rows are append-only. Application roles receive `INSERT`/`SELECT` only; no
  `UPDATE` or `DELETE` on `t_audit_log`.

## 5. Who uses the audit, and when

| User | Query | When |
| --- | --- | --- |
| Finance | Manual refunds, approvals, write-offs, and their approvers | Daily/monthly reconciliation and approval review |
| Operations | Why was this order closed or refunded? Which terminal did it? | Incident handling, stuck orders |
| Customer service | The customer says they paid but the order was closed | Disputes, chargebacks |
| Risk | Which terminal or employee repeatedly forces close or over-refunds? | Real-time alerts, periodic review |
| Internal audit/compliance | Was maker-checker enforced? Is every force close approved? | Quarterly/annual control testing |
| Engineering | Which business decision left the order in this state? | Postmortem; not the primary user |

Immediate operational state comes from the order/refund tables. `t_audit_log` may lag by the
relay interval, so an operations screen that must be strongly current reads the business tables
and shows a separate "audit pending" indicator when needed.

## 6. Event catalog: when to write, what to write

### 6.1 Write to `t_audit_log`

| Trigger | Aggregate | Event | Outcome | Key content |
| --- | --- | --- | --- | --- |
| Order creation | ORDER | `ORDER_CREATED` | `APPLIED` | orderNo, basketId, store, terminal, amounts, actor |
| Accepted FSM transition | ORDER | FSM event name (`PAY_SUCCESS`, `MANUAL_CANCEL`, `FORCE_CLOSE`, `EXPIRE`, `STATUS_CHECK`, `RESOLVE_MISMATCH`, …) | `APPLIED`, `IDEMPOTENT`, `ANOMALY_ALERT` | from/to state, reason, observation, paid amount, channel TxID, refundId if created |
| Manual operator action | ORDER | `MANUAL_CANCEL`, `FORCE_CLOSE`, `RESOLVE_MISMATCH`, `MANUAL_REFUND_RESOLVED` | `APPLIED` or `REJECTED` | actor, terminal, reason, approval reference |
| Approval decision | REFUND or ORDER | `MANUAL_REFUND_APPROVED`, `MANUAL_REFUND_REJECTED` | `APPLIED` | maker, checker, approval reference, evidence reference, amount |
| Refund created | REFUND | `REFUND_CREATED` | `APPLIED` | refundId, orderNo, origin (`AUTO`/`MANUAL`/`RECON`), amount, channel reason |
| Refund submitted/accepted | REFUND | `REFUND_SUBMITTED`, `REFUND_ACCEPTED` | `APPLIED` | refundId, channelTxId, gateway code |
| Refund settled | REFUND | `REFUND_SETTLED` | `APPLIED` | refundId, settled amount, callbackId |
| Refund failure/rejection/exhaustion | REFUND | `REFUND_FAILED`, `REFUND_REJECTED`, `REFUND_EXHAUSTED`, `REFUND_MANUAL_REQUIRED` | `FAILED`/`REJECTED` | failure code, retry count, outbox task id |
| Manual refund resolution | REFUND | `MANUAL_REFUND_RESOLVED`, `REFUND_WRITTEN_OFF` | `APPLIED` | operator, note, write-off amount, approval reference |
| Reconciliation discrepancy | ORDER | `RECONCILE_DISCREPANCY` | `FOUND` | expected vs observed, gateway code, run id |
| Reconciliation action | ORDER | `RECONCILE_CONFIRMED_UNPAID`, `RECONCILE_ACTION` | `APPLIED`/`RESOLVED` | actor (reconciler or operator), action, reason |
| Rejected transition | ORDER or REFUND | FSM event name or manual action | `REJECTED` | actor, from state, attempted event, reason |
| Authenticated authorisation failure tied to an order | ORDER | `AUTHZ_DENIED` | `REJECTED` | actor, target order, required role/token, reason |
| Anomalous duplicate/invariant violation | ORDER or REFUND | `DUPLICATE_PAYMENT`, `PAIR_MISMATCH`, `AMOUNT_MISMATCH` | `ANOMALY` | callbackId, expected vs actual, alert id |
| Online allocation shortfall | STORE | `ONLINE_ALLOCATION_SHORTFALL` | `OPEN` | store, sku, orderId, qty |

One audit row represents one business decision, not one database update. A single `PAY_SUCCESS`
that updates the order, items, inventory, and outbox still produces one audit row; if it also
creates a refund aggregate, a separate `REFUND_CREATED` row is written.

Document the stable event vocabulary in code constants. Do not invent event names in call sites.

### 6.2 Do not write to `t_audit_log`

- Byte-identical duplicate callbacks (`t_webhook_callback` + metric).
- Signature failures, replay attempts, unauthenticated access (security stream).
- Automatic retries that do not change a business decision (application logs/metrics).
- Lock acquisition, HTTP details, SQL timings, and other technical noise.
- Routine reconciliation matches (reconciliation report).
- Raw callback payloads (stored in `t_webhook_callback`).
- Gateway request/response bodies; store a code or a reference instead.

### 6.3 Security stream

At minimum:

- `SIGNATURE_INVALID`
- `REPLAY_REJECTED`
- `UNAUTHENTICATED_ACCESS`
- `RATE_LIMIT_REJECTED`
- `CROSS_STORE_ATTEMPT` (also audited as `AUTHZ_DENIED` when tied to an order)
- `MANAGER_TOKEN_INVALID` (also audited when tied to a force-close attempt)

Security events carry source IP, endpoint, method, result, reason, request ID, and rate-limit
state. They must not carry raw payloads, secrets, PAN, CVV, or full PII. The stream is
rate-limited, sampled, and retained under the security policy, not the business-audit policy.

## 7. Data model

### 7.1 `t_audit_log`

```sql
CREATE TABLE t_audit_log (
    id BIGINT NOT NULL AUTO_INCREMENT,
    event_id CHAR(36) NULL,
    aggregate_type VARCHAR(64) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    `event` VARCHAR(64) NOT NULL,
    from_state VARCHAR(32) NULL,
    to_state VARCHAR(32) NULL,
    outcome VARCHAR(32) NOT NULL,
    actor VARCHAR(128) NULL,
    occurred_at DATETIME(6) NULL,
    detail JSON NULL,
    version BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_audit_event_id (event_id),
    KEY idx_audit_aggregate_time (aggregate_type, aggregate_id, occurred_at),
    KEY idx_audit_created (created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
```

- `event_id` and `occurred_at` are nullable during the migration window. The relay populates both;
  after the backfill window they become `NOT NULL`. MySQL unique indexes permit multiple `NULL`
  values, so existing rows do not conflict.
- `actor` stores a canonical string such as `MANAGER:emp-2048@POS-07/S-001`. If operations need
  indexed lookups by person, add `actor_id` later rather than parsing `actor`.
- `detail` stores the full event envelope. Key fields are projected into columns for indexing;
  the envelope keeps the event self-contained and replayable.

### 7.2 `t_audit_outbox`

```sql
CREATE TABLE t_audit_outbox (
    id BIGINT NOT NULL AUTO_INCREMENT,
    event_id CHAR(36) NOT NULL,
    aggregate_type VARCHAR(64) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    actor VARCHAR(128) NULL,
    payload JSON NOT NULL,
    status VARCHAR(16) NOT NULL,
    retry_count INT NOT NULL DEFAULT 0,
    next_retry_at DATETIME(6) NOT NULL,
    last_error VARCHAR(1024) NULL,
    version BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_audit_outbox_event_id (event_id),
    KEY idx_audit_outbox_status_retry (status, next_retry_at),
    KEY idx_audit_outbox_aggregate_time (aggregate_type, aggregate_id, occurred_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
```

Status values: `PENDING`, `SENT`, `DEAD_LETTER`.

### 7.3 `t_gateway_outbox`

The previous `t_outbox_event` is renamed to `t_gateway_outbox`. It continues to hold `REFUND`,
`STATUS_CHECK`, and `CLOSE_ORDER` tasks. The rename distinguishes gateway delivery work from
audit materialisation and prevents the two queues from sharing retry and retention policy.

### 7.4 Aggregate types

| `aggregate_type` | `aggregate_id` | Example |
| --- | --- | --- |
| `ORDER` | local order id | Payment, cancel, force close, reconciliation |
| `REFUND` | `refund_id` | Creation, submission, settlement, rejection, manual resolution |
| `STORE` | `store_id` | Inventory shortfall |

### 7.5 Payload-to-column mapping

| Payload field | `t_audit_log` column |
| --- | --- |
| `eventId` | `event_id` |
| `occurredAt` | `occurred_at` |
| `aggregateType` | `aggregate_type` |
| `aggregateId` | `aggregate_id` |
| `eventType` | `event` |
| `fromState` / `toState` | `from_state` / `to_state` |
| `outcome` | `outcome` |
| `actor` | `actor` (canonical string) |
| All remaining fields | `detail` JSON |

## 8. Payload schema

The outbox payload is the audit event snapshot at decision time. The relay must not read the
business tables to enrich it; later business changes must not rewrite history.

### 8.1 Envelope, version 1

```json
{
  "schemaVersion": 1,
  "eventId": "5f0c8e2a-...",
  "occurredAt": "2026-12-04T10:15:30.123Z",
  "aggregateType": "ORDER",
  "aggregateId": "1001",
  "eventType": "PAY_SUCCESS",
  "fromState": "PAYING",
  "toState": "PAID",
  "outcome": "APPLIED",
  "source": "WEBHOOK",
  "actor": {
    "type": "SYSTEM",
    "id": "webhook",
    "terminalId": null,
    "storeId": "S-001",
    "requestId": "req-..."
  },
  "correlation": {
    "orderNo": "ORD-20261204-001",
    "basketId": "B-889",
    "refundId": null,
    "channelTxId": "TXN-...",
    "callbackId": "CB-..."
  },
  "money": {
    "orderAmountMinor": 12900,
    "paidAmountMinor": 12900,
    "settledAmountMinor": null,
    "currency": "CNY"
  },
  "reason": null,
  "detail": {
    "decisionKind": "APPLIED",
    "amountMatch": true,
    "inventory": "CONSUMED"
  }
}
```

### 8.2 Manual refund approval

```json
{
  "schemaVersion": 1,
  "eventId": "9a71d0c4-...",
  "occurredAt": "2026-12-04T10:20:00.000Z",
  "aggregateType": "REFUND",
  "aggregateId": "RF-ORD-20261204-001-01",
  "eventType": "MANUAL_REFUND_APPROVED",
  "fromState": "PENDING_APPROVAL",
  "toState": "APPROVED",
  "outcome": "APPLIED",
  "source": "MANUAL",
  "actor": {
    "type": "MANAGER",
    "id": "emp-2048",
    "terminalId": "POS-07",
    "storeId": "S-001",
    "requestId": "req-..."
  },
  "correlation": {
    "orderNo": "ORD-20261204-001",
    "basketId": "B-889",
    "refundId": "RF-ORD-20261204-001-01",
    "channelTxId": "TXN-...",
    "callbackId": null,
    "approvalRef": "APR-2026-001"
  },
  "money": {
    "orderAmountMinor": 12900,
    "paidAmountMinor": 12900,
    "refundAmountMinor": 12900,
    "settledAmountMinor": null,
    "currency": "CNY"
  },
  "reason": {
    "code": "LATE_PAYMENT_AFTER_FORCE_CLOSE",
    "note": "Gateway portal confirms payment after force close",
    "approverId": "emp-2048"
  },
  "detail": {
    "origin": "MANUAL",
    "maker": "emp-1024",
    "checker": "emp-2048",
    "evidenceRef": "gateway-query-2026-12-04"
  }
}
```

### 8.3 Rejected force close

Rejected events are written directly to `t_audit_log` using the same envelope, but `toState` is
`null`, `outcome` is `REJECTED`, and `reason.code` carries the rule id.

```json
{
  "schemaVersion": 1,
  "eventId": "b31f7a80-...",
  "occurredAt": "2026-12-04T10:25:00.000Z",
  "aggregateType": "ORDER",
  "aggregateId": "1001",
  "eventType": "FORCE_CLOSE",
  "fromState": "PAID",
  "toState": null,
  "outcome": "REJECTED",
  "source": "POS",
  "actor": {
    "type": "MANAGER",
    "id": "emp-2048",
    "terminalId": "POS-07",
    "storeId": "S-001",
    "requestId": "req-..."
  },
  "correlation": {
    "orderNo": "ORD-20261204-001",
    "basketId": "B-889",
    "refundId": null,
    "channelTxId": "TXN-...",
    "callbackId": null
  },
  "money": {
    "orderAmountMinor": 12900,
    "paidAmountMinor": 12900,
    "settledAmountMinor": null,
    "currency": "CNY"
  },
  "reason": {
    "code": "RULE_8_FORCE_CLOSE_AFTER_PAYMENT",
    "note": "Captured money must be resolved through refund or reconciliation"
  },
  "detail": {
    "decisionKind": "REJECTED",
    "attemptedTarget": "FORCE_CLOSED"
  }
}
```

### 8.4 Payload rules

- **Self-contained.** Freeze the facts at decision time. Never re-read the order/refund table to
  fill gaps.
- **Schema versioned.** Add `schemaVersion`; do not silently rename or repurpose fields.
- **No raw payloads.** Store `callbackId`, not the callback body.
- **No sensitive data.** No PAN, CVV, tokens, secrets, passwords, or full PII. Actor and customer
  references are IDs, not names, phone numbers, or addresses.
- **No large objects.** Screenshots, PDFs, and evidence files are referenced by id or hash.
- **Validated.** The relay validates required fields. A malformed payload becomes `DEAD_LETTER`
  with a P1 alert; it is not retried forever.
- **Size.** Keep the payload small (a few KB). If an event needs more, store a reference in
  `t_audit_log.detail` and the payload in controlled object storage.

## 9. Transaction semantics

| Path | What the business transaction writes | Propagation | If the write fails |
| --- | --- | --- | --- |
| Order creation | `t_audit_outbox` row | `REQUIRED` | Business rolls back |
| Accepted FSM transition | `t_audit_outbox` row | `REQUIRED` | Business rolls back |
| Manual action/approval | `t_audit_outbox` row | `REQUIRED` | Business rolls back |
| Refund lifecycle | `t_audit_outbox` row | `REQUIRED` | Business rolls back |
| Reconciliation discrepancy/action | `t_audit_outbox` row | `REQUIRED` | Business rolls back |
| Rejected transition | `t_audit_log` row | `REQUIRES_NEW` | Log + metric; return the rejection |
| Authenticated authorisation failure tied to an order | `t_audit_log` row | `REQUIRES_NEW` | Log + metric; return the rejection |
| Anomalous duplicate/invariant violation | `t_audit_log` row | `REQUIRES_NEW` | Log + metric; keep processing the callback |
| Security event | Security stream | Not part of the business transaction | Does not affect business |

### 9.1 Why the accepted path is asynchronous

The business transaction must not depend on the audit table's availability, lock profile, or
write latency. It writes one lightweight outbox row, which is enough to guarantee that the audit
intent survives a crash. The relay materialises the row later.

The intent is still synchronous: if the outbox insert fails, the business transaction rolls back.
This is the boundary of "business continues, audit compensates". It compensates **materialisation**,
not **intent**.

### 9.2 Why rejected paths are direct

A rejected decision produces no business change. The surrounding transaction will often roll back
or throw. If the audit row joined that transaction, it would disappear. `REQUIRES_NEW` commits the
evidence independently. Because the business outcome is already "no change", an audit failure is
logged and counted rather than converted into a different API error.

### 9.3 Implementation notes

- Split the current uniform `REQUIRES_NEW` audit writer into `recordAccepted` (writes
  `t_audit_outbox`, `REQUIRED`) and `recordRejected` (writes `t_audit_log`, `REQUIRES_NEW`).
- Do not rely on `@Transactional` through a self-invocation. Each public audit method owns its
  annotation; shared insertion logic is a private method.
- `REQUIRES_NEW` suspends the outer transaction and uses a second connection. Monitor pool usage;
  rejected paths should be low volume. A rejection storm belongs to rate limiting, not unbounded
  audit writes.
- For creation failures there is no committed order id. Use the merchant `orderNo` as the
  aggregate id, or introduce an `ORDER_REQUEST` aggregate; never reference an uncommitted row id.
- Include the aggregate `version` observed at decision time in `detail` when rejecting, so the
  evidence shows which version the guard evaluated.

## 10. Relay and sweeper

### 10.1 Components

- `AuditOutboxRelay` — materialisation logic. Claims one pending row, inserts `t_audit_log`,
  marks the outbox row `SENT`.
- `AuditAfterCommitDispatcher` — trigger registered inside the business transaction. After
  commit, submits the `event_id` to an executor.
- `AuditOutboxSweeper` — scheduled trigger. Finds `PENDING` rows with
  `next_retry_at <= now()` and invokes the same relay.

The sweeper is not a second relay. It is a retry trigger that shares the same materialisation,
idempotency, and marking logic.

### 10.2 Materialisation transaction

For each event:

1. Claim the row: conditional update or `SELECT ... FOR UPDATE SKIP LOCKED` on `PENDING`.
2. In one short transaction:
   - `INSERT INTO t_audit_log (...)` with `event_id`.
   - `UPDATE t_audit_outbox SET status = 'SENT' ...`.
3. On duplicate `event_id`, treat as already materialised and mark `SENT`. At-least-once delivery
   therefore produces exactly one audit row.
4. On failure, increment `retry_count`, set `next_retry_at` with exponential backoff, and keep
   `PENDING`.
5. After `MAX_RETRY_COUNT` (6), set `DEAD_LETTER`, raise a P1 alert, and expose the row for
   manual replay.

### 10.3 Ordering

Order the audit timeline by `occurred_at` and `id`, not `created_at`. For a single aggregate,
process events in that order; a single sweeper worker is the simplest guarantee. With multiple
workers, partition by `(aggregate_type, aggregate_id)` or use `SKIP LOCKED` with a per-aggregate
ordering check. Out-of-order materialisation is tolerated, but the read query must sort by
`occurred_at`.

### 10.4 Observability

Metrics and alerts:

- `payment.audit.outbox.pending` — count by status.
- `payment.audit.outbox.oldest_age_seconds` — alert when it exceeds the acceptable lag.
- `payment.audit.outbox.retries` and `dead_letters`.
- `payment.audit.materialisation.latency`.
- `payment.audit.failures` — existing counter.

A dead-letter row is a financial-control incident: it means a committed business decision has no
audit record yet.

## 11. Failure matrix

| Failure | Effect | Handling |
| --- | --- | --- |
| Business commits, relay down | Audit lags | Sweeper continues; oldest-age alert |
| Relay inserts audit, crashes before marking `SENT` | Duplicate delivery | `event_id` unique key absorbs it |
| `t_audit_log` unavailable | Audit lags | Retry; business unaffected |
| Outbox row retries exhausted | Audit missing | `DEAD_LETTER` + P1; manual replay |
| Process crashes after commit, before afterCommit trigger | Audit lags | Sweeper finds the `PENDING` row |
| Outbox insert fails in the business transaction | Business rolls back | The only deliberate synchronous coupling |
| Rejected-path audit insert fails | Rejection still returned | Log + metric; no business change to roll back |
| Malformed payload | Cannot materialise | `DEAD_LETTER` + P1; do not retry forever |

## 12. Query patterns

Order timeline:

```sql
SELECT occurred_at, `event`, from_state, to_state, outcome, actor, detail
FROM t_audit_log
WHERE aggregate_type = 'ORDER' AND aggregate_id = ?
ORDER BY occurred_at, id;
```

Refund timeline:

```sql
SELECT occurred_at, `event`, from_state, to_state, outcome, actor, detail
FROM t_audit_log
WHERE aggregate_type = 'REFUND' AND aggregate_id = ?
ORDER BY occurred_at, id;
```

Manual refund approvals:

```sql
SELECT occurred_at, aggregate_id, actor, outcome, detail
FROM t_audit_log
WHERE aggregate_type = 'REFUND'
  AND `event` IN ('MANUAL_REFUND_APPROVED', 'MANUAL_REFUND_RESOLVED', 'REFUND_WRITTEN_OFF')
ORDER BY occurred_at;
```

Rejected force closes:

```sql
SELECT occurred_at, aggregate_id, actor, detail
FROM t_audit_log
WHERE aggregate_type = 'ORDER'
  AND `event` = 'FORCE_CLOSE'
  AND outcome = 'REJECTED'
ORDER BY occurred_at;
```

Current order/refund state still comes from `t_order` / `t_refund_order`. Audit answers "who, why,
and what was attempted"; business tables answer "what is the state now".

## 13. Retention, tamper evidence, and privacy

- **Append-only.** Grant the application `INSERT`/`SELECT` on `t_audit_log`; no `UPDATE` or
  `DELETE`. Corrections are new events, not edits.
- **Tamper evidence.** For higher assurance, add a hash chain over `(event_id, occurred_at,
  payload_hash)` or periodic signed digests. This is optional for the reference implementation
  but should be recorded as a future control.
- **Retention.** Business/financial audit is retained for the finance and legal retention period;
  security logs follow the security policy; technical logs are short-lived. If cardholder data is
  in scope, PCI DSS requires at least 12 months of audit history with the most recent 3 months
  readily available. Local payment regulation may require longer; confirm with compliance.
- **Privacy.** No PAN, CVV, tokens, secrets, or full PII. Use IDs and references. Raw callbacks
  stay in `t_webhook_callback` under their own retention.
- **Access.** Reading the audit trail is itself a privileged action; log audit queries in the
  security stream.

## 14. Migration

The repository has no deployed environments and `V1__schema.sql` is the baseline, so the rename
and new columns are applied directly to V1 rather than through a `V2` migration. If a deployed
environment appears, switch to an additive `V2` migration before applying.

Changes:

- `t_outbox_event` → `t_gateway_outbox`, including index names.
- New `t_audit_outbox` table.
- `t_audit_log` gains nullable `event_id` and `occurred_at`, a unique key on `event_id`, and an
  aggregate/time index replacing the aggregate-only index.
- `OutboxEventEntity` table mapping and the native `markSent` query point at
  `t_gateway_outbox`.
- Tests that reference the old table name or assert the schema are updated.

Later implementation slices:

1. Add `AuditOutboxEntity`, repository, relay, after-commit dispatcher, and sweeper.
2. Split `AuditService` into accepted (outbox) and rejected (direct) paths.
3. Populate `event_id` and `occurred_at` on direct audit writes.
4. Add order-creation audit and route inventory shortfall through the outbox.
5. Add refund and manual-approval services with `REFUND` audit events.
6. Tighten `t_audit_log.event_id` and `occurred_at` to `NOT NULL` after backfill.

Older design documents still refer to `t_outbox_event`; this document supersedes that name.

## 15. Test plan

Test-first, with names that state the behaviour.

Schema:

- `schemaContainsGatewayOutboxAuditOutboxAndAuditColumns` — tables, columns, unique keys, and the
  aggregate/time index exist.

Accepted path:

- `acceptedTransitionWritesAuditOutboxInBusinessTransaction` — one outbox row, no direct audit row.
- `outboxWriteFailureRollsBackBusinessChange` — no order/refund change and no outbox row.
- `relayMaterialisesAuditRowAndMarksOutboxSent`.
- `duplicateRelayDeliveryProducesOneAuditRow` — same `event_id`.
- `relayRetriesTransientFailureWithBackoff`.
- `relayDeadLettersMalformedPayloadAndAlerts`.
- `afterCommitAndSweeperRaceConvergeOnOneAuditRow`.

Rejected path:

- `rejectedTransitionWritesAuditRowThatSurvivesBusinessRollback`.
- `rejectedAuditFailureDoesNotChangeRejectionOutcome`.
- `rejectedForceCloseOnPaidOrderRecordsActorAndRuleId`.

Refund aggregate:

- `refundLifecycleEventsUseRefundAggregate` — `aggregate_type='REFUND'`, `aggregate_id=refund_id`.
- `manualRefundApprovalRecordsMakerCheckerAndApprovalReference`.

Boundaries:

- `routineDuplicateCallbackDoesNotWriteBusinessAudit` — callback row + metric only.
- `anomalousDuplicateCallbackWritesAuditAndAlert`.
- `signatureFailureAndReplayDoNotWriteBusinessAudit`.
- `routineReconciliationMatchDoesNotWriteAudit`.
- `reconciliationDiscrepancyWritesAudit`.

Queries/consistency:

- `orderTimelineOrdersByOccurredAt`.
- `auditLagIsVisibleInOutboxMetrics`.

## 16. Open questions

- Add `actor_id` for indexed actor queries, or keep the canonical `actor` string?
- Adopt a hash chain now or defer to a production-hardening slice?
- Exact retention periods per jurisdiction and business unit.
- Multi-instance sweeper claiming strategy (`SKIP LOCKED` vs a single leader).
- Whether the audit trail must also be mirrored to an external immutable store.

## 17. References

- [Business invariants](../../invariants.md)
- [Project specification](../../spec.md)
- [State machine](../../state-machine.md)
- [2026-12-02 design](2026-12-02-resilient-payment-fsm-design.md)
