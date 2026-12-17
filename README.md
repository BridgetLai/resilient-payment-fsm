# resilient-payment-fsm

A production-grade Java reference implementation of a **resilient payment and order state machine engine** for an offline retail POS platform that accepts aggregated QR payments over unreliable networks.

The project models the hard parts of payment consistency rather than CRUD:

- Cryptographic webhook verification (HMAC-SHA256 / RSA2) with constant-time comparison and anti-replay windows
- Lock-free idempotency and cooldown filters built on native Redis primitives and Lua scripts
- Owner-token-safe distributed locks with strictly separated order-level and item-level granularity
- A table-driven, O(1) finite state machine with guard predicates and database CAS optimistic locking
- Transactional outbox for gateway side effects, with after-commit dispatch and a backoff poller for compensation
- Explicit handling of gateway outages (`FORCE_CLOSE`), payment expiry, out-of-order callbacks, late payments, reconciliation, and partial refunds with zero financial loss

## Tech stack

| Concern | Choice |
| --- | --- |
| Language / runtime | Java 21 |
| Framework | Spring Boot 3.3+ |
| Persistence | MySQL 8.0, Spring Data JPA with native SQL CAS updates |
| Distributed coordination | `StringRedisTemplate` + custom Lua scripts (no Redisson) |
| Security | `javax.crypto.Mac`, `java.security.Signature`, `MessageDigest.isEqual` |
| Testing | JUnit 5, Testcontainers (MySQL + Redis), multi-threaded race tests |

## Modules

| Module | Contents |
| --- | --- |
| `channel-spi` | Channel-facing contracts only: `PaymentGatewayClient`, `PaymentGatewayAdapter`, `WebhookAdapter`, command/result records, and the normalized domain vocabulary they share. No Spring, JPA, or transport dependency. |
| `payment-service` | The engine application: FSM, pipelines, outboxes, schedulers, HTTP API, adapters, and tests. |

A channel team compiles against `channel-spi` alone, implements the two interfaces, and ships an
adapter jar that the service discovers as a Spring bean. `PaymentPipeline`,
`OrderTransitionTable`, and `FsmEngine` stay inside `payment-service` and are not a public API.

## Documentation

- [docs/spec.md](docs/spec.md) — full specification: architecture, the five-layer defense pipeline, and the sixteen required state transitions.
- [docs/state-machine.md](docs/state-machine.md) — state diagram, state inventory, transition matrix, and rejected events.
- [docs/api.md](docs/api.md) — HTTP contract for POS, webhook, internal, and demo endpoints.
- [docs/openapi.yaml](docs/openapi.yaml) — machine-readable API contract.
- [docs/invariants.md](docs/invariants.md) — numbered business invariants (`INV-1` … `INV-9`).
- [docs/test-traceability.md](docs/test-traceability.md) — transition and invariant coverage ledger.

## Status

The FSM, persistence, Redis defense layers, gateway adapter, payment and refund pipelines,
transactional outboxes, reconciliation schedulers, audit relay, and the POS/webhook/internal HTTP
APIs are implemented. The demo profile exposes deterministic simulation endpoints for end-to-end
runs.

## Client terminals and order lines

Orders can be created by a POS, web, H5, or API client. The terminal policy is server-side
configuration (`orders.terminal-policies`): POS requires a store, terminal, basket, and SKU lines;
web/H5/API may omit the retail context and may send either SKU lines or an amount-only request.
Amount-only orders create one synthetic allocation item so the existing refund invariants still
apply. Inventory is optional (`inventory.mode=local|none`), so a deployment without local stock can
run the payment core without inventory tables.

## Multi-channel gateway routing

`PaymentGatewayClient` is the core port. Every channel implements `PaymentGatewayAdapter` and keeps
its vendor DTOs, signatures, and error codes inside the adapter. `PaymentGatewayRouter` selects the
adapter from the order's `channel`; an unknown channel falls back to `gateway.default-channel`.

```yaml
gateway:
  default-channel: default
  call-timeout: 3s
  request-threads: 4
  request-queue: 16
  outbox-threads: 1
  outbox-queue: 32
  channels:
    jdpay:
      merchant-id: M001
      currency: CNY
      mode: UP
      query-timeout: 3s
      call-timeout: 2s
```

Adding a channel means adding an adapter bean and its configuration; the FSM, payment pipeline, and
outbox do not change. The demo profile uses `FakePaymentGateway` as the default adapter.

Every channel gets its own bounded request pool and outbox pool. Synchronous calls run on the
request pool with a per-call timeout; outbox rows are dispatched per channel in parallel, so a slow
or hung channel cannot occupy another channel's threads. A full pool rejects new work instead of
running it on the caller's thread. The HTTP client and its connection pool belong to the channel
adapter, because each vendor SDK has its own transport.

Webhook callbacks are routed by channel path: `/api/v1/webhooks/{channel}/pay` and
`/api/v1/webhooks/{channel}/refund`. A channel implements `WebhookAdapter` for its header names,
canonical string, signature verification, and payload mapping; the controller receives normalized
payloads only. The legacy `/pay` and `/refund` paths use the default channel.

Every `ActionType` has exactly one `ActionHandler` bean. `ActionHandlerRegistry` fails application
startup if a handler is missing or duplicated, so an action can never be silently skipped.

## Build and test

```bash
# Requires JDK 21 and Docker (Testcontainers)
./mvnw verify
```

## Run locally

Start MySQL 8 and Redis 7 in the background:

```bash
docker compose up -d
```

Then run the application against those dependencies:

```bash
./mvnw spring-boot:run -pl payment-service
```

The service starts on `http://localhost:8080`. POS and operations callers present an
HMAC-SHA256-signed compact bearer token carrying their tenant binding, scopes, and expiry;
internal endpoints use `X-Internal-Token`. Token signing is configured with
`security.token-secret` (`TOKEN_SECRET`).

### Demo profile

The demo profile supplies deterministic gateway and webhook secrets and enables the simulation
endpoints under `/api/v1/internal/demo`:

```bash
./mvnw spring-boot:run -pl payment-service -Dspring-boot.run.profiles=demo
```

Demo credentials:

| Credential | Value |
| --- | --- |
| POS | `./scripts/token.sh pos S001 T01` |
| Ops | `./scripts/token.sh ops M001` |
| Manager override | `demo-manager-token` |
| Internal | `demo-internal-token` |
| Webhook secret | `dev-secret` |

Bearer tokens are compact HMAC-SHA256 tokens carrying the tenant binding, scopes, and expiry.
`scripts/token.sh` mints demo tokens with `DEMO_TOKEN_SECRET` (default `demo-token-secret`); the
same secret must be configured as `security.token-secret` (`TOKEN_SECRET`).

Demo helpers seed the store pool, expire an order immediately, script gateway outcomes, and set
the gateway availability mode.

### Cashier demo UI

With the demo profile running, open `http://localhost:8080/cashier.html` in a browser. The page
provides a cashier flow without curl:

1. Enter a store and terminal to obtain a POS token and seed the demo inventory for `SKU-1`,
   `SKU-2`, and `SKU-3`.
2. Create an order with one or more product lines, display its amount and QR, and watch order
   status polling.
3. Simulate gateway payment success or failure, and cancel an unpaid order.
4. Use the **Gateway callbacks** panel to trigger callbacks in any order, including amount
   mismatch, wrong transaction id/merchant, unknown refund id, and refund success/failure
   callbacks for every refund row.
5. After payment, initiate an item refund and simulate refund success or failure.
6. Inspect the order's gateway outbox, audit outbox, audit log, and callback trace.

The page calls the existing POS APIs plus demo-only endpoints under `/api/v1/demo/cashier/`.
Those endpoints exist only with the `demo` profile; the browser never receives webhook secrets.

### End-to-end script

With the demo profile running:

```bash
./scripts/e2e.sh
```

The script exercises the happy path, a partial item refund, a lost callback that becomes a late
payment, manager force close, and the main illegal-call responses. It signs webhooks with
`scripts/sign.sh` using `DEMO_WEBHOOK_SECRET` (default `dev-secret`). Override `BASE_URL`,
`INTERNAL_TOKEN`, or `MANAGER_TOKEN` when running against another host.

Stop the dependencies with `docker compose down` (add `-v` to delete the data volumes).

## License

To be decided.
