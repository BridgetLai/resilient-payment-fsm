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

## Documentation

- [docs/spec.md](docs/spec.md) — full specification: architecture, the five-layer defense pipeline, and the sixteen required state transitions.
- [docs/state-machine.md](docs/state-machine.md) — state diagram, state inventory, transition matrix, and rejected events.

## Status

Repository scaffolded. Implementation in progress.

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
./mvnw spring-boot:run
```

The service starts on `http://localhost:8080`. It currently exposes no business endpoints; startup only verifies that the Spring context can reach MySQL and Redis.

Stop the dependencies with `docker compose down` (add `-v` to delete the data volumes).

## License

To be decided.
