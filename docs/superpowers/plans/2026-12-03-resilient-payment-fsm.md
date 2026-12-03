# Resilient Payment FSM Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build a production-grade Java reference implementation of the offline POS payment and order state machine described in the spec, API contract, and design decisions.

**Architecture:** A pure table-driven FSM sits at the centre, wrapped by a five-layer pipeline: webhook security, Redis idempotency/cooldown, owner-token distributed locks, a short ACID transaction with CAS and a transactional outbox, and after-commit/sweeper delivery. Inventory is a local store pool with non-blocking reservation and asynchronous propagation. The gateway is abstracted behind one client with a deterministic fake for tests and demos.

**Tech Stack:** Java 21, Spring Boot 3.3.5, MySQL 8.0, Redis 7, Spring Data JPA, Flyway, JUnit 5, Testcontainers, Jackson, Micrometer/Actuator.

**Spec:** `docs/superpowers/specs/2026-12-02-resilient-payment-fsm-design.md` (with `docs/spec.md`, `docs/state-machine.md`, `docs/api.md`, `docs/openapi.yaml`).

## Global Constraints

- Java 21, Spring Boot 3.3.5, MySQL 8.0, Redis 7, JUnit 5, Testcontainers.
- No Redisson. Use `StringRedisTemplate` and Lua scripts only.
- Money is `long amountMinor` plus ISO currency `CNY`; database columns are `BIGINT`; never use floats.
- One local merchant order maps to exactly one gateway transaction. The same local order number is never submitted for payment twice.
- No same-order retry and no split payments. Re-collection closes the old order and creates a new normal order with the same `basketId`.
- A definitive `PAY_FAILED` stays `PAY_FAILED`, is never converted to `EXPIRED`, releases the reservation and basket guard immediately, and is cleaned up asynchronously by the system.
- `CLOSE_ORDER` is a system-initiated asynchronous cleanup task. Always name the close actor: cashier manual close, manager force close, system cleanup close, or reconciliation close.
- A callback must match both `orderNo` and `channelTxId`. A mismatched pair is an invariant violation: store, alert, reject; never process or refund it against that order.
- Inventory defaults to `PHYSICAL_PRIORITY`: an in-store sale wins over an online hold and records `ONLINE_ALLOCATION_SHORTFALL`.
- Every state change goes through the FSM, CAS, and audit. Controllers never write order tables.
- Duplicate callbacks return 200 and never 5xx.
- All committed text (code comments, Javadoc, docs, commit messages) is English.

## Review Focus

1. **Duplicate success handling.** Same `channelTxId` must be idempotent; a different `channelTxId` on the same order is an invariant violation, not a refund. Tests live in Task 16.
2. **Webhook authenticity and replay.** Bad signature, stale timestamp, and reused nonce must be rejected before Redis/MySQL; duplicate valid callbacks return 200. Tests in Tasks 10 and 23.
3. **Refund invariants.** Quantity and money must both be guarded; over-refund and partial-settlement mismatches must reach an explicit state, not a silent no-op. Tests in Task 18.
4. **Close-result ambiguity.** Vendor business codes must map to normalized results; `ALREADY_PAID` must be confirmed by a status query before refunding. Tests in Tasks 11 and 19.
5. **Tenant and privilege boundaries.** A POS token for one store cannot read or mutate another store's orders; force close requires a valid manager token. Tests in Tasks 21 and 22.

---

## File Structure

```
src/main/java/com/resilientpay/payment/
├── PaymentFsmApplication.java
├── config/            ClockConfig, SchedulingConfig, AsyncConfig, SecurityProperties,
│                      GatewayProperties, InventoryProperties, WebMvcConfig
├── domain/
│   ├── money/         Money
│   ├── order/         OrderState, OrderEvent, OrderSnapshot, OrderItemSnapshot,
│   │                  GatewayObservation, ObservationStatus
│   ├── refund/        RefundStatus, RefundSnapshot
│   └── context/       TransitionContext, PaymentEventPayload, RefundEventPayload,
│                      ManualResolutionOutcome
├── fsm/               TransitionOutcome, TransitionKind, ActionType, Transition,
│                      TransitionDecision, FsmEngine, OrderTransitionTable, Guards
├── persistence/
│   ├── entity/        OrderEntity, OrderItemEntity, RefundOrderEntity, OutboxEventEntity,
│   │                  AuditLogEntity, WebhookCallbackEntity, StoreInventoryEntity,
│   │                  InventoryReservationEntity, InventoryCommandEntity
│   ├── repository/    all Spring Data + native CAS repositories
│   └── mapper/        OrderMapper, RefundMapper, OutboxMapper
├── redis/             RedisKeys, LuaScripts, DistributedLock, IdempotencyFilter,
│                      RefundCooldownFilter
├── security/          WebhookCanonicalizer, SignatureVerifier, HmacSha256Verifier,
│                      Rsa2Verifier, ReplayGuard, WebhookVerificationService, AuthPrincipal
├── gateway/           PaymentGatewayClient, GatewayCloseResult, GatewayRefundResult,
│                      GatewayPaymentObservation, GatewayRefundObservation, RefundCommand,
│                      FakePaymentGateway, JdPayCodeMapper
├── service/           PaymentPipeline, OrderService, PaymentService, RefundService,
│                      ExpiryService, ForceCloseService, ReconciliationService,
│                      InventoryService, InventoryReconciler, OrderQueryService,
│                      OutboxService, DuplicatePaymentReconciler, AuditService
├── outbox/            OutboxProcessor, AfterCommitDispatcher, OutboxSweeper,
│                      StalePaymentScanner, InventoryCommandProcessor, CloseOrderProcessor
├── web/               PosOrderController, OrderQueryController, WebhookController,
│                      InternalController, DemoController, GlobalExceptionHandler,
│                      AuthInterceptor, RateLimitFilter, dto/*
└── demo/              DemoGatewayController, DemoClock
src/main/resources/
├── application.yml
├── application-demo.yml
└── db/migration/V1__schema.sql
src/test/java/com/resilientpay/payment/  (mirrors main)
scripts/
├── sign.sh
└── e2e.sh
```

---

### Task 1: Build setup, profiles, and clock

**Files:**
- Modify: `pom.xml`
- Modify: `src/main/resources/application.yml`
- Create: `src/main/resources/application-demo.yml`
- Create: `src/main/java/com/resilientpay/payment/config/ClockConfig.java`
- Create: `src/main/java/com/resilientpay/payment/config/SchedulingConfig.java`
- Create: `src/main/java/com/resilientpay/payment/config/AsyncConfig.java`
- Test: `src/test/java/com/resilientpay/payment/ApplicationWiringTest.java`

**Interfaces:**
- Produces: `Clock clock()` bean (UTC), `@EnableScheduling`, `@EnableAsync`, Flyway enabled, Jackson `FAIL_ON_UNKNOWN_PROPERTIES=true`.

- [ ] **Step 1: Write the failing test**

```java
class ApplicationWiringTest extends AbstractIntegrationTest {
    @Autowired Clock clock;
    @Autowired Flyway flyway;

    @Test void clockIsUtcAndFlywayReady() {
        assertThat(clock.getZone()).isEqualTo(ZoneOffset.UTC);
        assertThat(flyway).isNotNull();
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=ApplicationWiringTest test`
Expected: FAIL because `Clock` and `Flyway` beans do not exist.

- [ ] **Step 3: Implement the configuration**

Add `flyway-core`, `flyway-mysql`, and `spring-boot-starter-actuator` to `pom.xml`. In `application.yml` set `spring.flyway.enabled: true`, `spring.jackson.deserialization.fail-on-unknown-properties: true`, `spring.mvc.problemdetails.enabled: false`, `server.shutdown: graceful`, and `spring.lifecycle.timeout-per-shutdown-phase: 20s`. Create a UTC `Clock` bean. Add `@EnableScheduling` and `@EnableAsync`. Create `application-demo.yml` with `demo.enabled: true`, a deterministic webhook secret, and short timeouts (`payment-timeout: 20s`, `pay-failed-grace: 2s`). Keep production defaults in `application.yml`.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=ApplicationWiringTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add pom.xml src/main/resources src/main/java/com/resilientpay/payment/config src/test/java/com/resilientpay/payment/ApplicationWiringTest.java
git commit -m "build: add flyway, profiles, scheduling, and UTC clock"
```

---

### Task 2: Money, enums, snapshots, and transition context

**Files:**
- Create: `src/main/java/com/resilientpay/payment/domain/money/Money.java`
- Create: `src/main/java/com/resilientpay/payment/domain/order/OrderState.java`
- Create: `src/main/java/com/resilientpay/payment/domain/order/OrderEvent.java`
- Create: `src/main/java/com/resilientpay/payment/domain/order/ObservationStatus.java`
- Create: `src/main/java/com/resilientpay/payment/domain/order/GatewayObservation.java`
- Create: `src/main/java/com/resilientpay/payment/domain/order/OrderItemSnapshot.java`
- Create: `src/main/java/com/resilientpay/payment/domain/order/OrderSnapshot.java`
- Create: `src/main/java/com/resilientpay/payment/domain/refund/RefundStatus.java`
- Create: `src/main/java/com/resilientpay/payment/domain/refund/RefundSnapshot.java`
- Create: `src/main/java/com/resilientpay/payment/domain/context/PaymentEventPayload.java`
- Create: `src/main/java/com/resilientpay/payment/domain/context/RefundEventPayload.java`
- Create: `src/main/java/com/resilientpay/payment/domain/context/ManualResolutionOutcome.java`
- Create: `src/main/java/com/resilientpay/payment/domain/context/TransitionContext.java`
- Test: `src/test/java/com/resilientpay/payment/domain/DomainModelTest.java`

**Interfaces:**
- Produces:
  - `record Money(String currency, long amountMinor)` with `plus`, `minus`, `isZero`, `compareTo`.
  - `enum OrderState { PAYING, PAID, AMOUNT_MISMATCH, PAY_FAILED, CLOSED, EXPIRED, FORCE_CLOSED, ABNORMAL_REFUNDING, REFUNDING, PARTIAL_REFUNDED, FULL_REFUNDED, REFUND_MANUAL_REQUIRED }`
  - `enum OrderEvent { PAY_SUCCESS, PAY_FAILED, RETRY_PAYMENT, MANUAL_CANCEL, EXPIRE, FORCE_CLOSE, RESOLVE_MISMATCH, APPLY_ITEM_REFUND, REFUND_CALLBACK_SUCCESS, REFUND_CALLBACK_FAILED, REFUND_REJECTED, REFUND_FAILED_EXHAUSTED, MANUAL_REFUND_RESOLVED, STATUS_CHECK, RECONCILE_CONFIRMED_UNPAID }`
  - `enum ObservationStatus { PAID, UNPAID, CLOSED, UNREACHABLE }`
  - `record GatewayObservation(ObservationStatus status, Long paidAmountMinor, String currency, String merchantId, String orderNo, String channelTxId, Instant observedAt)`
  - `record OrderItemSnapshot(long id, String sku, int qty, long unitPriceMinor, int refundableQty, long refundableAmountMinor, long version)`
  - `record OrderSnapshot(long id, String orderNo, String merchantId, String storeId, String terminalId, String basketId, String currency, long orderAmountMinor, Long paidAmountMinor, String channelTxId, OrderState status, long version, boolean needReconcile, boolean gatewayClosed, Instant paymentTimeoutAt, Instant payFailedAt, List<OrderItemSnapshot> items, List<RefundSnapshot> refunds)`
  - `record RefundSnapshot(long id, String refundId, long orderId, Long itemId, long amountMinor, int refundedQty, RefundStatus status, String failureCode, long version)`
  - `record TransitionContext(OrderSnapshot order, List<RefundSnapshot> refunds, GatewayObservation observation, Long paidAmountMinor, String currency, String merchantId, String orderNo, String channelTxId, boolean amountMatch, boolean timeoutElapsed, boolean managerOverrideValid, boolean approvalValid, int retryCount, int maxRetryCount, Instant now)`

- [ ] **Step 1: Write the failing test**

```java
class DomainModelTest {
    @Test void moneyAddsAndSubtractsExactly() {
        assertThat(new Money("CNY", 12800).minus(new Money("CNY", 4800)))
            .isEqualTo(new Money("CNY", 8000));
    }

    @Test void everyOrderStateHasAnEventEntryPoint() {
        assertThat(OrderState.values()).hasSize(12);
        assertThat(OrderEvent.values()).contains(
            OrderEvent.PAY_SUCCESS, OrderEvent.FORCE_CLOSE, OrderEvent.STATUS_CHECK,
            OrderEvent.RECONCILE_CONFIRMED_UNPAID);
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=DomainModelTest test`
Expected: FAIL with missing classes.

- [ ] **Step 3: Implement the records and enums**

Use immutable records. Reject currency mismatch in `Money` arithmetic with `IllegalArgumentException`. Keep snapshots free of Spring and JPA annotations.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=DomainModelTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/domain src/test/java/com/resilientpay/payment/domain
git commit -m "feat: add domain money, states, events, and snapshots"
```

---

### Task 3: FSM engine and payment transitions (rules 1–11)

**Files:**
- Create: `src/main/java/com/resilientpay/payment/fsm/TransitionOutcome.java`
- Create: `src/main/java/com/resilientpay/payment/fsm/TransitionKind.java`
- Create: `src/main/java/com/resilientpay/payment/fsm/ActionType.java`
- Create: `src/main/java/com/resilientpay/payment/fsm/Transition.java`
- Create: `src/main/java/com/resilientpay/payment/fsm/TransitionDecision.java`
- Create: `src/main/java/com/resilientpay/payment/fsm/FsmEngine.java`
- Create: `src/main/java/com/resilientpay/payment/fsm/OrderTransitionTable.java`
- Test: `src/test/java/com/resilientpay/payment/fsm/PaymentTransitionMatrixTest.java`

**Interfaces:**
- Produces:
  - `enum TransitionOutcome { MOVE, SAME_STATE, REJECT }`
  - `enum TransitionKind { ACCEPT, IDEMPOTENT, ANOMALY_ALERT, RETRYABLE, DUPLICATE_PAYMENT_ALERT, NEEDS_QUERY }`
  - `enum ActionType { ALLOCATE_PAID_AMOUNT, CONSUME_INVENTORY, RELEASE_INVENTORY, ENQUEUE_REFUND, ENQUEUE_STATUS_CHECK, ENQUEUE_CLOSE_ORDER, RAISE_ALERT, REFRESH_READ_CACHE, AUDIT }`
  - `record Transition(OrderEvent event, Predicate<TransitionContext> guard, TransitionOutcome outcome, OrderState target, TransitionKind kind, Set<ActionType> actions, String reason)`
  - `record TransitionDecision(TransitionOutcome outcome, TransitionKind kind, OrderState target, Set<ActionType> actions, String reason)`
  - `FsmEngine.decide(OrderState state, OrderEvent event, TransitionContext context)`.
  - `OrderTransitionTable.build()` returns `Map<OrderState, Map<OrderEvent, List<Transition>>>`.

- [ ] **Step 1: Write the failing test**

```java
class PaymentTransitionMatrixTest {
    private final FsmEngine engine = new FsmEngine(new OrderTransitionTable().build());

    @Test void rule1_paySuccessMatchingAmountMovesToPaid() {
        var decision = engine.decide(PAYING, PAY_SUCCESS, ctx().amountMatch(true).build());
        assertThat(decision.outcome()).isEqualTo(MOVE);
        assertThat(decision.target()).isEqualTo(PAID);
        assertThat(decision.actions()).contains(ALLOCATE_PAID_AMOUNT, CONSUME_INVENTORY);
    }

    @Test void rule2_paySuccessMismatchFreezes() {
        assertThat(engine.decide(PAYING, PAY_SUCCESS, ctx().amountMatch(false).build()).target())
            .isEqualTo(AMOUNT_MISMATCH);
    }

    @Test void rule4a_failureStaysFailedAndReleasesNothing() {
        var decision = engine.decide(PAYING, PAY_FAILED, ctx().build());
        assertThat(decision.target()).isEqualTo(PAY_FAILED);
        assertThat(decision.actions()).contains(RELEASE_INVENTORY, ENQUEUE_CLOSE_ORDER);
    }

    @Test void rule10_latePaymentOnExpiredBecomesAbnormalRefund() {
        var decision = engine.decide(EXPIRED, PAY_SUCCESS, ctx().build());
        assertThat(decision.target()).isEqualTo(ABNORMAL_REFUNDING);
        assertThat(decision.actions()).contains(ENQUEUE_REFUND, RELEASE_INVENTORY);
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=PaymentTransitionMatrixTest test`
Expected: FAIL with missing FSM classes.

- [ ] **Step 3: Implement the engine and payment rows**

Create a test fixture builder `TransitionContextFixture` with defaults and chainable methods `amountMatch`, `observation`, `item`, `applyQty`, `refundAmount`, `settledRefund`, `paidAmount`, and `refundableQty`; it keeps the test snippets short. `FsmEngine` performs an O(1) lookup by state and event, then evaluates guards in order; the first passing guard wins. If a state/event pair exists but no guard passes, return `REJECT` with a typed reason. If no pair exists, return `UNSUPPORTED` via a `REJECT` decision with reason `UNSUPPORTED`. Register rows for rules 1–11 and the rejected/no-op cases in `docs/state-machine.md`. `PAY_FAILED` actions are `RELEASE_INVENTORY` and `ENQUEUE_CLOSE_ORDER` (system cleanup close); `RETRY_PAYMENT` remains a registered row for spec parity but is never emitted by the application.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=PaymentTransitionMatrixTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/fsm src/test/java/com/resilientpay/payment/fsm/PaymentTransitionMatrixTest.java
git commit -m "feat: add table-driven FSM and payment transitions"
```

---

### Task 4: FSM refund and reconciliation transitions (rules 12–16)

**Files:**
- Modify: `src/main/java/com/resilientpay/payment/fsm/OrderTransitionTable.java`
- Create: `src/main/java/com/resilientpay/payment/fsm/RefundGuards.java`
- Test: `src/test/java/com/resilientpay/payment/fsm/RefundTransitionMatrixTest.java`

**Interfaces:**
- Consumes: Task 3 FSM types.
- Produces: rows for rules 12–16 and the idempotent/rejected table; guard predicates for item quantity/money, refund callback matching, full-refund invariant, and status-check observations.

- [ ] **Step 1: Write the failing test**

```java
class RefundTransitionMatrixTest {
    private final FsmEngine engine = new FsmEngine(new OrderTransitionTable().build());

    @Test void rule12_overRefundIsRejected() {
        var decision = engine.decide(PAID, APPLY_ITEM_REFUND, ctx()
            .item(refundableQty(1), refundableAmount(4800))
            .applyQty(2).refundAmount(9600).build());
        assertThat(decision.outcome()).isEqualTo(REJECT);
    }

    @Test void rule13b_fullRefundRequiresZeroRefundableQuantity() {
        var decision = engine.decide(REFUNDING, REFUND_CALLBACK_SUCCESS, ctx()
            .settledRefund(12800).paidAmount(12800).refundableQty(0).build());
        assertThat(decision.target()).isEqualTo(FULL_REFUNDED);
    }

    @Test void rule13d_quantityMoneyDisagreementGoesManual() {
        var decision = engine.decide(REFUNDING, REFUND_CALLBACK_SUCCESS, ctx()
            .settledRefund(12800).paidAmount(12800).refundableQty(1).build());
        assertThat(decision.target()).isEqualTo(REFUND_MANUAL_REQUIRED);
        assertThat(decision.actions()).contains(RAISE_ALERT);
    }

    @Test void rule16e_onlyClosedUnpaidClearsNeedReconcile() {
        var open = engine.decide(EXPIRED, RECONCILE_CONFIRMED_UNPAID,
            ctx().observation(UNPAID).build());
        var closed = engine.decide(EXPIRED, RECONCILE_CONFIRMED_UNPAID,
            ctx().observation(CLOSED).build());
        assertThat(open.outcome()).isEqualTo(REJECT);
        assertThat(closed.outcome()).isEqualTo(SAME_STATE);
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=RefundTransitionMatrixTest test`
Expected: FAIL because the refund rows are missing.

- [ ] **Step 3: Implement the refund/reconciliation rows**

Add guards: `applyQty > 0`, `refundableQty >= applyQty`, `refundableAmount >= refundAmount`; refund callback `refundId` matches an in-flight refund and the amount matches the request; full-refund invariant; `STATUS_CHECK`/`RECONCILE_CONFIRMED_UNPAID` observation mapping. Add an `ABNORMAL_REFUNDING` invariant-failure row to `REFUND_MANUAL_REQUIRED` when the settled amount is not the actual paid amount. Add idempotent absorption rows for same-TxID duplicate `PAY_SUCCESS` and duplicate `PAY_FAILED`.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=RefundTransitionMatrixTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/fsm src/test/java/com/resilientpay/payment/fsm/RefundTransitionMatrixTest.java
git commit -m "feat: add refund and reconciliation transitions"
```

---

### Task 5: Amount allocation and refund math

**Files:**
- Create: `src/main/java/com/resilientpay/payment/domain/money/AmountAllocator.java`
- Create: `src/main/java/com/resilientpay/payment/domain/money/RefundMath.java`
- Create: `src/main/java/com/resilientpay/payment/domain/money/RefundInvariants.java`
- Test: `src/test/java/com/resilientpay/payment/domain/money/MoneyMathTest.java`

**Interfaces:**
- Produces:
  - `AmountAllocator.allocate(long paidAmountMinor, List<Long> weightsMinor) -> List<Long>`; sum equals `paidAmountMinor`; the remainder goes to the last positive-weight item.
  - `RefundMath.refundAmountForQty(OrderItemSnapshot item, int qty) -> long`.
  - `RefundInvariants.isFullyRefunded(long paidAmountMinor, List<RefundSnapshot> refunds, List<OrderItemSnapshot> items) -> boolean`.

- [ ] **Step 1: Write the failing test**

```java
class MoneyMathTest {
    @Test void allocationSumAlwaysEqualsPaidAmount() {
        var allocated = AmountAllocator.allocate(12800, List.of(6400, 6400));
        assertThat(allocated).containsExactly(6400, 6400);
    }

    @Test void allocationPutsRemainderOnLastItem() {
        assertThat(AmountAllocator.allocate(100, List.of(1, 1, 1)))
            .containsExactly(33, 33, 34);
    }

    @Test void fullRefundRequiresNoInFlightRefundsAndZeroQuantities() {
        assertThat(RefundInvariants.isFullyRefunded(12800, List.of(settled(12800)),
            List.of(item(0)))).isTrue();
        assertThat(RefundInvariants.isFullyRefunded(12800, List.of(settled(12800)),
            List.of(item(1)))).isFalse();
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=MoneyMathTest test`
Expected: FAIL with missing classes.

- [ ] **Step 3: Implement the pure functions**

Reject zero/negative weights. Never return a negative allocation. Use minor units only.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=MoneyMathTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/domain/money src/test/java/com/resilientpay/payment/domain/money
git commit -m "feat: add pro-rata allocation and refund invariants"
```

---

### Task 6: Flyway schema

**Files:**
- Create: `src/main/resources/db/migration/V1__schema.sql`
- Test: `src/test/java/com/resilientpay/payment/persistence/SchemaMigrationTest.java`

**Interfaces:**
- Produces tables: `t_order`, `t_order_item`, `t_refund_order`, `t_outbox_event`, `t_audit_log`, `t_webhook_callback`, `t_store_inventory`, `t_inventory_reservation`, `t_inventory_command`.

- [ ] **Step 1: Write the failing test**

```java
class SchemaMigrationTest extends AbstractIntegrationTest {
    @Autowired JdbcTemplate jdbc;

    @Test void schemaContainsCoreTablesAndBasketGuard() {
        var tables = jdbc.queryForList(
            "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE()",
            String.class);
        assertThat(tables).contains("t_order", "t_order_item", "t_refund_order", "t_outbox_event",
            "t_audit_log", "t_webhook_callback", "t_store_inventory",
            "t_inventory_reservation", "t_inventory_command");
        assertThat(jdbc.queryForObject(
            "SELECT COUNT(*) FROM information_schema.statistics WHERE table_name='t_order' AND index_name='uk_active_basket'",
            Integer.class)).isEqualTo(1);
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=SchemaMigrationTest test`
Expected: FAIL because the tables do not exist.

- [ ] **Step 3: Write the migration**

Create all tables with `BIGINT` money columns, `version BIGINT NOT NULL`, UTC `DATETIME(6)` timestamps, unique `order_no`, unique `(order_id, item_id)` on reservations and inventory, unique `refund_id`, unique `idempotency_key` on inventory commands, indexes on `(status, next_retry_at)` for outboxes, and a `STORED` generated column `active_basket_key` with a unique index covering `PAYING` and `AMOUNT_MISMATCH`. `t_order` must include `store_id`, `terminal_id`, `basket_id`, `gateway_closed`, and `need_reconcile`. Do not include `PAY_FAILED` in the active key.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=SchemaMigrationTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/resources/db/migration/V1__schema.sql src/test/java/com/resilientpay/payment/persistence/SchemaMigrationTest.java
git commit -m "feat: add Flyway schema for orders, refunds, outbox, and inventory"
```

---

### Task 7: JPA entities, mappers, and read repositories

**Files:**
- Create: `src/main/java/com/resilientpay/payment/persistence/entity/*.java`
- Create: `src/main/java/com/resilientpay/payment/persistence/repository/OrderRepository.java`
- Create: `src/main/java/com/resilientpay/payment/persistence/repository/OrderItemRepository.java`
- Create: `src/main/java/com/resilientpay/payment/persistence/repository/RefundOrderRepository.java`
- Create: `src/main/java/com/resilientpay/payment/persistence/repository/OutboxEventRepository.java`
- Create: `src/main/java/com/resilientpay/payment/persistence/repository/AuditLogRepository.java`
- Create: `src/main/java/com/resilientpay/payment/persistence/repository/WebhookCallbackRepository.java`
- Create: `src/main/java/com/resilientpay/payment/persistence/repository/StoreInventoryRepository.java`
- Create: `src/main/java/com/resilientpay/payment/persistence/repository/InventoryReservationRepository.java`
- Create: `src/main/java/com/resilientpay/payment/persistence/repository/InventoryCommandRepository.java`
- Create: `src/main/java/com/resilientpay/payment/persistence/mapper/OrderMapper.java`
- Create: `src/main/java/com/resilientpay/payment/persistence/mapper/RefundMapper.java`
- Create: `src/main/java/com/resilientpay/payment/persistence/mapper/OutboxMapper.java`
- Test: `src/test/java/com/resilientpay/payment/persistence/PersistenceRoundTripTest.java`

**Interfaces:**
- Produces repositories with `findByOrderNo`, `findByOrderId`, `findByRefundId`, `findByStatusAndNextRetryAtLessThanEqual`, and mapper methods `toSnapshot(OrderEntity)` and `toSnapshot(RefundOrderEntity)`.

- [ ] **Step 1: Write the failing test**

```java
class PersistenceRoundTripTest extends AbstractIntegrationTest {
    @Autowired OrderRepository orders;
    @Autowired OrderMapper mapper;

    @Test void orderAndItemsRoundTrip() {
        var entity = orders.save(OrderFixtures.newPayingOrder("S001-T01-1"));
        assertThat(mapper.toSnapshot(entity).orderNo()).isEqualTo("S001-T01-1");
        assertThat(mapper.toSnapshot(entity).items()).hasSize(2);
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=PersistenceRoundTripTest test`
Expected: FAIL with missing entities/repositories.

- [ ] **Step 3: Implement entities, repositories, and mappers**

Use `@Entity`, `@Table`, `@Version` on entities but keep CAS writes in native queries. Do not expose entities from services. Store item prices and amounts in minor units.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=PersistenceRoundTripTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/persistence src/test/java/com/resilientpay/payment/persistence
git commit -m "feat: add JPA entities, mappers, and read repositories"
```

---

### Task 8: Native CAS repositories

**Files:**
- Modify: repositories from Task 7
- Test: `src/test/java/com/resilientpay/payment/persistence/CasRepositoryTest.java`

**Interfaces:**
- Produces:
  - `OrderRepository.casStatus(long id, OrderState expected, long version, OrderState target, boolean needReconcile, boolean gatewayClosed, Long paidAmountMinor, String channelTxId) -> int`
  - `OrderItemRepository.casRefund(long id, int qty, long amountMinor, long version) -> int`
  - `StoreInventoryRepository.casReserve(String storeId, String sku, int qty) -> int`
  - `StoreInventoryRepository.casConsumeOrRelease(String storeId, String sku, int qty, boolean consume) -> int`
  - `OutboxEventRepository.markSent(long id, long version) -> int`

- [ ] **Step 1: Write the failing test**

```java
class CasRepositoryTest extends AbstractIntegrationTest {
    @Autowired OrderRepository orders;

    @Test void staleVersionUpdateAffectsZeroRows() {
        var order = fixtures.persistPayingOrder();
        int updated = orders.casStatus(order.getId(), PAYING, order.getVersion() - 1,
            PAID, false, false, 12800L, "tx-1");
        assertThat(updated).isZero();
    }

    @Test void activeBasketUniqueIndexRejectsSecondPayIngOrder() {
        fixtures.persistPayingOrderForBasket("basket-1");
        assertThatThrownBy(() -> fixtures.persistPayingOrderForBasket("basket-1"))
            .isInstanceOf(DataIntegrityViolationException.class);
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=CasRepositoryTest test`
Expected: FAIL with missing CAS methods.

- [ ] **Step 3: Implement native CAS queries**

Use `@Modifying @Query(nativeQuery = true)` with exact `WHERE id = ? AND status = ? AND version = ?` and item predicates `refundable_qty >= ? AND refundable_amount >= ?`. The store reservation query must use `allocated_qty - online_hold_qty - pos_hold_qty >= ?`.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=CasRepositoryTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/persistence src/test/java/com/resilientpay/payment/persistence/CasRepositoryTest.java
git commit -m "feat: add native CAS updates and basket uniqueness tests"
```

---

### Task 9: Redis keys, Lua lock, idempotency, cooldown

**Files:**
- Create: `src/main/java/com/resilientpay/payment/redis/RedisKeys.java`
- Create: `src/main/java/com/resilientpay/payment/redis/LuaScripts.java`
- Create: `src/main/java/com/resilientpay/payment/redis/DistributedLock.java`
- Create: `src/main/java/com/resilientpay/payment/redis/IdempotencyFilter.java`
- Create: `src/main/java/com/resilientpay/payment/redis/RefundCooldownFilter.java`
- Test: `src/test/java/com/resilientpay/payment/redis/RedisDefenceTest.java`

**Interfaces:**
- Produces:
  - `RedisKeys.orderLock(long orderId)`, `itemLock(long itemId)`, `idempotency(String key)`, `refundCooldown(long orderId, long itemId, int qty)`.
  - `DistributedLock.tryLock(String key, Duration ttl) -> Optional<LockHandle>`; `LockHandle.release()`.
  - `IdempotencyFilter.tryAcquire(String key, Duration ttl) -> boolean`.
  - `RefundCooldownFilter.tryAcquire(long orderId, long itemId, int qty, boolean force) -> boolean`.

- [ ] **Step 1: Write the failing test**

```java
class RedisDefenceTest extends AbstractIntegrationTest {
    @Autowired DistributedLock lock;

    @Test void lockCannotBeReleasedByAnotherOwner() {
        var a = lock.tryLock("lock:order:1", Duration.ofSeconds(5)).orElseThrow();
        var b = lock.tryLock("lock:order:1", Duration.ofSeconds(5));
        assertThat(b).isEmpty();
        a.release();
        assertThat(lock.tryLock("lock:order:1", Duration.ofSeconds(5))).isPresent();
    }

    @Test void idempotencyKeyIsSingleUseUntilTtl() {
        assertThat(idempotency.tryAcquire("order-1", Duration.ofSeconds(5))).isTrue();
        assertThat(idempotency.tryAcquire("order-1", Duration.ofSeconds(5))).isFalse();
    }

    @Test void cooldownIsBypassableWithForce() {
        assertThat(cooldown.tryAcquire(1, 2, 1, false)).isTrue();
        assertThat(cooldown.tryAcquire(1, 2, 1, false)).isFalse();
        assertThat(cooldown.tryAcquire(1, 2, 1, true)).isTrue();
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=RedisDefenceTest test`
Expected: FAIL with missing classes.

- [ ] **Step 3: Implement the Redis layer**

Use `DefaultRedisScript` for owner-checked release:
`if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end`.
Acquire with `SET key owner NX PX ttl`. Use bounded spin with a total wait of 200 ms. Idempotency uses `SET key 1 NX EX ttl`. Cooldown uses `SET cooldown:refund:{orderId}:{itemId}:{qty} 1 NX EX 10` unless `force`.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=RedisDefenceTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/redis src/test/java/com/resilientpay/payment/redis
git commit -m "feat: add Redis lock, idempotency, and refund cooldown"
```

---

### Task 10: Webhook canonicalization, signatures, and replay guard

**Files:**
- Create: `src/main/java/com/resilientpay/payment/security/WebhookCanonicalizer.java`
- Create: `src/main/java/com/resilientpay/payment/security/SignatureVerifier.java`
- Create: `src/main/java/com/resilientpay/payment/security/HmacSha256Verifier.java`
- Create: `src/main/java/com/resilientpay/payment/security/Rsa2Verifier.java`
- Create: `src/main/java/com/resilientpay/payment/security/ReplayGuard.java`
- Create: `src/main/java/com/resilientpay/payment/security/WebhookVerificationService.java`
- Create: `src/main/java/com/resilientpay/payment/config/SecurityProperties.java`
- Test: `src/test/java/com/resilientpay/payment/security/WebhookSecurityTest.java`

**Interfaces:**
- Produces:
  - `String canonicalize(String timestamp, String nonce, byte[] rawBody)`.
  - `boolean verify(String canonical, String signature)` on each verifier.
  - `void checkAndStore(long timestamp, String nonce)` throws `ReplayRejectedException`.
  - `VerifiedWebhook verify(WebhookHeaders headers, byte[] rawBody)`.

- [ ] **Step 1: Write the failing test**

```java
class WebhookSecurityTest extends AbstractIntegrationTest {
    @Autowired WebhookCanonicalizer canonicalizer;
    @Autowired ReplayGuard replayGuard;
    private final HmacSha256Verifier verifier = new HmacSha256Verifier("dev-secret");
    private final Instant now = Instant.now();

    @Test void validHmacPassesAndTamperedBodyFails() {
        var body = "{\"orderNo\":\"A1\"}".getBytes(UTF_8);
        var canonical = canonicalizer.canonicalize("1764800000", "n-1", body);
        var signature = verifier.sign(canonical);
        assertThat(verifier.verify(canonical, signature)).isTrue();
        assertThat(verifier.verify(canonical, signature + "x")).isFalse();
    }

    @Test void staleTimestampIsRejected() {
        assertThatThrownBy(() -> replayGuard.checkAndStore(now.minusSeconds(301).getEpochSecond(), "n"))
            .isInstanceOf(ReplayRejectedException.class);
    }

    @Test void nonceCannotBeReused() {
        replayGuard.checkAndStore(now.getEpochSecond(), "same");
        assertThatThrownBy(() -> replayGuard.checkAndStore(now.getEpochSecond(), "same"))
            .isInstanceOf(ReplayRejectedException.class);
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=WebhookSecurityTest test`
Expected: FAIL with missing security classes.

- [ ] **Step 3: Implement the verifiers and replay guard**

Canonical string is `timestamp + "\n" + nonce + "\n" + rawBody` decoded as UTF-8. Use `Mac` for HMAC and `Signature` for RSA2. Compare with `MessageDigest.isEqual`. Store nonces in Redis with a 600-second TTL (twice the ±300-second window), so a future-dated timestamp cannot outlive its nonce; reject timestamps outside ±300 seconds. Whitelist algorithms from `SecurityProperties`; never trust `sign_type` from the payload.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=WebhookSecurityTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/security src/main/java/com/resilientpay/payment/config/SecurityProperties.java src/test/java/com/resilientpay/payment/security
git commit -m "feat: add webhook signature, timestamp, and nonce verification"
```

---

### Task 11: Gateway abstraction, fake gateway, and JD Pay code mapping

**Files:**
- Create: `src/main/java/com/resilientpay/payment/gateway/PaymentGatewayClient.java`
- Create: `src/main/java/com/resilientpay/payment/gateway/GatewayPaymentObservation.java`
- Create: `src/main/java/com/resilientpay/payment/gateway/GatewayCloseResult.java`
- Create: `src/main/java/com/resilientpay/payment/gateway/GatewayRefundResult.java`
- Create: `src/main/java/com/resilientpay/payment/gateway/GatewayRefundObservation.java`
- Create: `src/main/java/com/resilientpay/payment/gateway/RefundCommand.java`
- Create: `src/main/java/com/resilientpay/payment/gateway/FakePaymentGateway.java`
- Create: `src/main/java/com/resilientpay/payment/gateway/JdPayCodeMapper.java`
- Create: `src/main/java/com/resilientpay/payment/config/GatewayProperties.java`
- Test: `src/test/java/com/resilientpay/payment/gateway/GatewayTest.java`

**Interfaces:**
- Produces:
  - `PaymentGatewayClient.queryPayment(String orderNo)`, `closeOrder(String orderNo)`, `refund(RefundCommand)`, `queryRefund(String refundId)`.
  - `enum CloseOutcome { CLOSED, ALREADY_PAID, NEEDS_QUERY, RETRYABLE_FAILURE, NON_RETRYABLE_FAILURE }`.
  - `record GatewayCloseResult(CloseOutcome outcome, GatewayPaymentObservation payment)`.
  - `enum RefundAcceptance { ACCEPTED, RETRYABLE_FAILURE, NON_RETRYABLE_REJECTION }`.
  - `JdPayCodeMapper.mapCloseCode(String code, String message) -> CloseOutcome`.
  - `JdPayCodeMapper.mapRefundCode(String code, String message) -> RefundAcceptance`.

- [ ] **Step 1: Write the failing test**

```java
class GatewayTest {
    @Test void jdPayCodesMapToDomainResults() {
        assertThat(JdPayCodeMapper.mapCloseCode("0000", "" )).isEqualTo(CLOSED);
        assertThat(JdPayCodeMapper.mapCloseCode("JMPT100006", "")).isEqualTo(ALREADY_PAID);
        assertThat(JdPayCodeMapper.mapCloseCode("00001", "")).isEqualTo(NEEDS_QUERY);
        assertThat(JdPayCodeMapper.mapCloseCode("00008", "")).isEqualTo(NON_RETRYABLE_FAILURE);
        assertThat(JdPayCodeMapper.mapCloseCode("99998", "")).isEqualTo(NEEDS_QUERY);
    }

    @Test void fakeGatewayCanScriptOutageAndPayment() {
        fakeGateway.script(ORDER, GatewayPaymentObservation.paid(ORDER, "tx-1", 12800));
        assertThat(gateway.queryPayment(ORDER).status()).isEqualTo(PAID);
        fakeGateway.setMode(GatewayMode.DOWN);
        assertThat(gateway.queryPayment(ORDER).status()).isEqualTo(UNREACHABLE);
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=GatewayTest test`
Expected: FAIL with missing gateway classes.

- [ ] **Step 3: Implement the gateway and fake**

`FakePaymentGateway` is the default bean outside tests and supports scripted `PAID`, `UNPAID`, `CLOSED`, `UNREACHABLE`, `RETRYABLE_FAILURE`, and `NON_RETRYABLE_FAILURE` per order/refund, plus a global `UP`/`DOWN` mode for demo scenarios. `JdPayCodeMapper` maps the user-provided JD Pay codes: success, expired/cancelled, already paid, needs-query, retryable, and non-retryable groups. Do not claim vendor coverage beyond the documented codes.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=GatewayTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/gateway src/main/java/com/resilientpay/payment/config/GatewayProperties.java src/test/java/com/resilientpay/payment/gateway
git commit -m "feat: add gateway abstraction, fake gateway, and JD Pay code mapping"
```

---

### Task 12: Inventory store pool and reservations

**Files:**
- Create: `src/main/java/com/resilientpay/payment/service/InventoryService.java`
- Create: `src/main/java/com/resilientpay/payment/service/InventoryReconciler.java`
- Create: `src/main/java/com/resilientpay/payment/config/InventoryProperties.java`
- Test: `src/test/java/com/resilientpay/payment/service/InventoryServiceTest.java`

**Interfaces:**
- Produces:
  - `ReservationResult reserve(OrderSnapshot order, List<OrderItemSnapshot> items)`; `ReservationResult` carries `boolean reserved`, `int shortfallQty`, `List<Long> reservationIds`.
  - `void consume(long orderId)`, `void release(long orderId)`, `boolean hasOpenReservations(long orderId)`.
  - `InventoryReconciler.reconcileStore(String storeId) -> List<Shortfall>`.

- [ ] **Step 1: Write the failing test**

```java
class InventoryServiceTest extends AbstractIntegrationTest {
    @Autowired InventoryService inventory;

    @Test void reserveDecrementsPosHoldAndCreatesReservation() {
        fixtures.storePool("S001", "SKU-1", allocated(10), onlineHold(0), safety(0));
        var result = inventory.reserve(fixtures.order("S001"), fixtures.items("SKU-1", 2));
        assertThat(result.reserved()).isTrue();
        assertThat(fixtures.storePool("S001", "SKU-1").posHoldQty()).isEqualTo(2);
    }

    @Test void onlineHoldShortfallIsRecordedUnderPhysicalPriority() {
        fixtures.storePool("S001", "SKU-1", allocated(1), onlineHold(1), safety(0));
        var result = inventory.reserve(fixtures.order("S001"), fixtures.items("SKU-1", 1));
        assertThat(result.reserved()).isTrue();
        assertThat(result.shortfallQty()).isEqualTo(1);
        assertThat(fixtures.shortfalls("S001")).hasSize(1);
    }

    @Test void releaseIsIdempotent() {
        var order = fixtures.reservedOrder("S001", "SKU-1", 2);
        inventory.release(order.id());
        inventory.release(order.id());
        assertThat(inventory.hasOpenReservations(order.id())).isFalse();
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=InventoryServiceTest test`
Expected: FAIL with missing service.

- [ ] **Step 3: Implement the store pool logic**

Reserve with the CAS from Task 8. On insufficient availability caused by `online_hold_qty`, apply `PHYSICAL_PRIORITY`: increment `pos_hold_qty` without the availability predicate, record `shortfall_qty`, insert an `ONLINE_ALLOCATION_SHORTFALL` event, and return success. A shortfall caused by another POS hold or exhausted allocation returns `reserved=false` with `INSUFFICIENT_STORE_STOCK`. Write `t_inventory_reservation` rows and `t_inventory_command` rows (`RESERVE`, `CONSUME`, `RELEASE`) in the same transaction.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=InventoryServiceTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/service/InventoryService.java src/main/java/com/resilientpay/payment/service/InventoryReconciler.java src/main/java/com/resilientpay/payment/config/InventoryProperties.java src/test/java/com/resilientpay/payment/service/InventoryServiceTest.java
git commit -m "feat: add store inventory pool with physical-priority shortfall"
```

---

### Task 13: Audit service with REQUIRES_NEW

**Files:**
- Create: `src/main/java/com/resilientpay/payment/service/AuditService.java`
- Test: `src/test/java/com/resilientpay/payment/service/AuditServiceTest.java`

**Interfaces:**
- Produces: `void record(long orderId, String event, OrderState from, OrderState to, String outcome, String actor, Map<String,Object> detail)` and `void recordRejected(...)`; both use `REQUIRES_NEW`.

- [ ] **Step 1: Write the failing test**

```java
class AuditServiceTest extends AbstractIntegrationTest {
    @Test void rejectedAuditSurvivesOuterRollback() {
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            audit.recordRejected(1, "PAY_SUCCESS", "INVALID_TRANSITION", Map.of("tx", "x"));
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(audits.findByOrderId(1)).hasSize(1);
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=AuditServiceTest test`
Expected: FAIL with missing service.

- [ ] **Step 3: Implement the audit service**

Use `@Transactional(propagation = Propagation.REQUIRES_NEW)` on the record methods. Serialize detail with Jackson. Never throw from audit failures into the business path; log and count.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=AuditServiceTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/service/AuditService.java src/test/java/com/resilientpay/payment/service/AuditServiceTest.java
git commit -m "feat: add durable audit service for rejected transitions"
```

---

### Task 14: Payment pipeline skeleton

**Files:**
- Create: `src/main/java/com/resilientpay/payment/service/PaymentPipeline.java`
- Create: `src/main/java/com/resilientpay/payment/service/TransitionResult.java`
- Test: `src/test/java/com/resilientpay/payment/service/PaymentPipelineTest.java`

**Interfaces:**
- Produces:
  - `TransitionResult handle(TriggerCommand command)`.
  - `record TriggerCommand(OrderEvent event, String orderNo, GatewayObservation observation, PaymentEventPayload payload, boolean managerOverrideValid, boolean approvalValid, String actor)`.
  - `record TransitionResult(OrderState status, TransitionDecision decision, boolean duplicate)`.

- [ ] **Step 1: Write the failing test**

```java
class PaymentPipelineTest extends AbstractIntegrationTest {
    @Test void gatewayObservationIsFetchedOutsideTheLock() {
        pipeline.handle(TriggerCommand.query(ORDER, EXPIRE, actor("scanner")));
        assertThat(lockProbe.wasHeldDuringGatewayCall()).isFalse();
    }

    @Test void lockIsReleasedWhenTheTransactionFails() {
        assertThatThrownBy(() -> pipeline.handle(TriggerCommand.failing(ORDER)))
            .isInstanceOf(RuntimeException.class);
        assertThat(lock.tryLock(RedisKeys.orderLock(orderId), Duration.ofSeconds(1))).isPresent();
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=PaymentPipelineTest test`
Expected: FAIL with missing pipeline.

- [ ] **Step 3: Implement the pipeline**

Implement Layer 1 (idempotency/cooldown), Layer 2 (order/item lock), and Layer 3 (short transaction: load snapshots, run FSM, apply actions, CAS, insert outbox/audit, register after-commit). Fetch any required gateway observation before lock acquisition. On a CAS conflict, re-read once and re-evaluate; never hold the lock during a network call. Release the lock in `finally`.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=PaymentPipelineTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/service/PaymentPipeline.java src/main/java/com/resilientpay/payment/service/TransitionResult.java src/test/java/com/resilientpay/payment/service/PaymentPipelineTest.java
git commit -m "feat: add five-layer payment pipeline skeleton"
```

---

### Task 15: Order creation, active-payment guard, and idempotency

**Files:**
- Create: `src/main/java/com/resilientpay/payment/service/OrderService.java`
- Create: `src/main/java/com/resilientpay/payment/service/OrderQueryService.java`
- Create: `src/main/java/com/resilientpay/payment/service/OrderCommand.java`
- Test: `src/test/java/com/resilientpay/payment/service/OrderServiceTest.java`

**Interfaces:**
- Produces:
  - `OrderSnapshot create(OrderCommand command)`.
  - `OrderSnapshot get(String orderNo, AuthPrincipal principal)`.
  - `record OrderCommand(String orderNo, String storeId, String terminalId, String basketId, String currency, List<ItemCommand> items, String actor)`.
  - `record ItemCommand(String sku, int qty)`.

- [ ] **Step 1: Write the failing test**

```java
class OrderServiceTest extends AbstractIntegrationTest {
    @Test void createReservesInventoryAndReturnsPaymentCode() {
        var order = orders.create(cmd("A1", "basket-1"));
        assertThat(order.status()).isEqualTo(PAYING);
        assertThat(order.channelTxId()).isEqualTo("fake-tx-A1");
        assertThat(inventory.hasOpenReservations(order.id())).isTrue();
    }

    @Test void duplicateOrderNoReturnsExistingOrder() {
        var first = orders.create(cmd("A1", "basket-1"));
        var second = orders.create(cmd("A1", "basket-1"));
        assertThat(second.id()).isEqualTo(first.id());
    }

    @Test void secondActiveOrderForBasketIsRejected() {
        orders.create(cmd("A1", "basket-1"));
        assertThatThrownBy(() -> orders.create(cmd("A2", "basket-1")))
            .isInstanceOf(ActivePaymentExistsException.class);
    }

    @Test void payFailedOrderDoesNotBlockTheBasket() {
        var first = orders.create(cmd("A1", "basket-1"));
        gateway.script(PAY_FAILED, "A1");
        pipeline.handle(TriggerCommand.payFailed("A1"));
        var second = orders.create(cmd("A2", "basket-1"));
        assertThat(second.status()).isEqualTo(PAYING);
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=OrderServiceTest test`
Expected: FAIL with missing service.

- [ ] **Step 3: Implement order creation**

Validate the token binding, order number, basket, currency, and items. Run the active-payment guard (`PAYING`, `AMOUNT_MISMATCH` only). Insert the order (`PAYING`) and items, reserve the local store pool with the generated order id, and insert reservation rows. Call the gateway for the payment code; if it is unavailable, return a retryable error while keeping the order `PAYING`, and a repeated create retries the payment-code step. A duplicate `orderNo` returns the existing order with `duplicate=true`.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=OrderServiceTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/service/OrderService.java src/main/java/com/resilientpay/payment/service/OrderQueryService.java src/main/java/com/resilientpay/payment/service/OrderCommand.java src/test/java/com/resilientpay/payment/service/OrderServiceTest.java
git commit -m "feat: add order creation, active-payment guard, and idempotency"
```

---

### Task 16: Payment events, late payment, and callback correlation

**Files:**
- Create: `src/main/java/com/resilientpay/payment/service/PaymentService.java`
- Create: `src/main/java/com/resilientpay/payment/service/CallbackCorrelationService.java`
- Test: `src/test/java/com/resilientpay/payment/service/PaymentServiceTest.java`

**Interfaces:**
- Produces:
  - `TransitionResult onPaySuccess(PaymentEventPayload payload)`.
  - `TransitionResult onPayFailed(PaymentEventPayload payload)`.
  - `CorrelationResult correlate(String orderNo, String channelTxId, String merchantId)`; `CorrelationResult` is `MATCHED`, `MISMATCH`, or `UNKNOWN_ORDER`.

- [ ] **Step 1: Write the failing test**

```java
class PaymentServiceTest extends AbstractIntegrationTest {
    @Test void sameTxIdDuplicateIsIdempotent() {
        var order = paidOrder("A1");
        var result = payments.onPaySuccess(paidPayload(order, "tx-A1"));
        assertThat(result.status()).isEqualTo(PAID);
        assertThat(result.duplicate()).isTrue();
    }

    @Test void mismatchedTxIdIsAnInvariantViolationAndDoesNotRefund() {
        var order = paidOrder("A1");
        var result = payments.onPaySuccess(paidPayload(order, "tx-OTHER"));
        assertThat(result.status()).isEqualTo(PAID);
        assertThat(result.duplicate()).isFalse();
        assertThat(refunds.findByOrderId(order.id())).isEmpty();
        assertThat(alerts).contains("INVARIANT_TXID_MISMATCH");
    }

    @Test void payFailedReleasesReservationImmediately() {
        var order = payingOrder("A1");
        payments.onPayFailed(failedPayload(order));
        assertThat(orders.get("A1").status()).isEqualTo(PAY_FAILED);
        assertThat(inventory.hasOpenReservations(order.id())).isFalse();
    }

    @Test void latePaySuccessOnExpiredOrderCreatesAbnormalRefund() {
        var order = expiredOrder("A1");
        var result = payments.onPaySuccess(paidPayload(order, order.channelTxId()));
        assertThat(result.status()).isEqualTo(ABNORMAL_REFUNDING);
        assertThat(refunds.findByOrderId(order.id())).hasSize(1);
    }

    @Test void concurrentDuplicateCallbacksProduceOneTransition() throws Exception {
        var order = payingOrder("A1");
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(8)) {
            var futures = IntStream.range(0, 8)
                .mapToObj(i -> pool.submit(() -> { start.await(); return payments.onPaySuccess(paidPayload(order, "tx-A1")); }))
                .toList();
            start.countDown();
            for (var f : futures) f.get();
        }
        assertThat(audits.countByOrderAndEvent(order.id(), "PAY_SUCCESS")).isEqualTo(1);
    }
}
```

Use a test-only `TestAlertSink` bean to capture P1 alerts; `alerts` in the snippets is that fixture.

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=PaymentServiceTest test`
Expected: FAIL with missing service.

- [ ] **Step 3: Implement payment handling**

Correlate by `(merchantId, orderNo, channelTxId)`. A same-TxID duplicate is absorbed. A different TxID is an invariant violation: store the callback, alert, and do not change state or refund. `PAY_FAILED` is final: release inventory, enqueue system cleanup `CLOSE_ORDER`, and do not block the basket. Late `PAY_SUCCESS` on a terminal state creates an order-level `ABNORMAL_REFUNDING` refund of the actual paid amount. `AMOUNT_MISMATCH` is frozen.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=PaymentServiceTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/service/PaymentService.java src/main/java/com/resilientpay/payment/service/CallbackCorrelationService.java src/test/java/com/resilientpay/payment/service/PaymentServiceTest.java
git commit -m "feat: add payment callbacks, late payment, and TxID correlation"
```

---

### Task 17: Cancel, force close, expiry, status check, and reconciliation

**Files:**
- Create: `src/main/java/com/resilientpay/payment/service/ExpiryService.java`
- Create: `src/main/java/com/resilientpay/payment/service/ForceCloseService.java`
- Create: `src/main/java/com/resilientpay/payment/service/ReconciliationService.java`
- Test: `src/test/java/com/resilientpay/payment/service/OrderLifecycleServiceTest.java`

**Interfaces:**
- Produces:
  - `TransitionResult cancel(String orderNo, String reason, AuthPrincipal principal)`.
  - `TransitionResult forceClose(String orderNo, String reason, AuthPrincipal principal, String managerToken)`.
  - `TransitionResult expire(String orderNo)`.
  - `TransitionResult statusCheck(String orderNo)`.

- [ ] **Step 1: Write the failing test**

```java
class OrderLifecycleServiceTest extends AbstractIntegrationTest {
    @Test void cashierCancelQueriesGatewayAndCloses() {
        var order = payingOrder("A1");
        gateway.script(UNPAID, "A1");
        var result = lifecycle.cancel("A1", "CUSTOMER_CHANGED_MIND", cashier());
        assertThat(result.status()).isEqualTo(CLOSED);
        assertThat(closeCommands.pendingFor("A1")).isNotEmpty();
    }

    @Test void cancelOnUnreachableGatewayKeepsState() {
        var order = payingOrder("A1");
        gateway.setMode(DOWN);
        assertThatThrownBy(() -> lifecycle.cancel("A1", "CUSTOMER_CHANGED_MIND", cashier()))
            .isInstanceOf(GatewayUnavailableException.class);
        assertThat(orders.get("A1").status()).isEqualTo(PAYING);
    }

    @Test void forceCloseRequiresManagerToken() {
        var order = payingOrder("A1");
        assertThatThrownBy(() -> lifecycle.forceClose("A1", "OUTAGE", cashier(), null))
            .isInstanceOf(ForbiddenException.class);
    }

    @Test void expiredOrderWithPaidObservationRefunds() {
        var order = expiredOrder("A1");
        gateway.script(PAID, "A1");
        var result = lifecycle.statusCheck("A1");
        assertThat(result.status()).isEqualTo(ABNORMAL_REFUNDING);
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=OrderLifecycleServiceTest test`
Expected: FAIL with missing services.

- [ ] **Step 3: Implement the lifecycle services**

Cashier manual close queries the gateway before changing state and closes synchronously on confirmed unpaid. Manager force close bypasses the synchronous gateway call, releases inventory, sets `need_reconcile=true`, and enqueues system cleanup close plus status check. Expiry follows the observation matrix. Status check maps `PAID`/`UNPAID`/`CLOSED`/`UNREACHABLE` per rules 16a–16f; only `CLOSED` clears `need_reconcile` for terminal orders.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=OrderLifecycleServiceTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/service/ExpiryService.java src/main/java/com/resilientpay/payment/service/ForceCloseService.java src/main/java/com/resilientpay/payment/service/ReconciliationService.java src/test/java/com/resilientpay/payment/service/OrderLifecycleServiceTest.java
git commit -m "feat: add cancel, force close, expiry, and reconciliation"
```

---

### Task 18: Refund initiation, settlement, failures, and manual resolution

**Files:**
- Create: `src/main/java/com/resilientpay/payment/service/RefundService.java`
- Create: `src/main/java/com/resilientpay/payment/service/RefundCommand.java`
- Test: `src/test/java/com/resilientpay/payment/service/RefundServiceTest.java`

**Interfaces:**
- Produces:
  - `RefundSnapshot initiateItemRefund(String orderNo, long itemId, int qty, boolean force, AuthPrincipal principal)`.
  - `TransitionResult onRefundCallback(RefundEventPayload payload)`.
  - `TransitionResult manualResolve(String orderNo, ManualResolutionOutcome outcome, String note, Long writeOffAmountMinor, AuthPrincipal principal)`.

- [ ] **Step 1: Write the failing test**

```java
class RefundServiceTest extends AbstractIntegrationTest {
    @Test void refundDeductsQuantityAndAmountAndEnqueuesOutbox() {
        var order = paidOrderWithTwoUnits("A1");
        var refund = refunds.initiateItemRefund("A1", itemId, 1, false, cashier());
        assertThat(refund.status()).isEqualTo(IN_FLIGHT);
        assertThat(items.get(itemId).getRefundableQty()).isEqualTo(1);
        assertThat(outbox.pendingRefundFor("A1")).isNotEmpty();
    }

    @Test void overRefundIsRejectedWithoutMutation() {
        var order = paidOrderWithTwoUnits("A1");
        assertThatThrownBy(() -> refunds.initiateItemRefund("A1", itemId, 3, false, cashier()))
            .isInstanceOf(OverRefundException.class);
        assertThat(items.get(itemId).getRefundableQty()).isEqualTo(2);
    }

    @Test void concurrentRefundsOnDifferentItemsBothSucceed() throws Exception { /* ExecutorService + CountDownLatch */ }

    @Test void duplicateSettlementCallbackIsIdempotent() {
        var order = refundingOrder("A1");
        var payload = refundSuccess(order, "RF-1", 4800);
        refunds.onRefundCallback(payload);
        var after = refunds.onRefundCallback(payload);
        assertThat(after.duplicate()).isTrue();
    }

    @Test void abnormalPartialSettlementGoesManual() {
        var order = abnormalRefundingOrder("A1");
        var result = refunds.onRefundCallback(refundSuccess(order, "RF-1", 3000));
        assertThat(result.status()).isEqualTo(REFUND_MANUAL_REQUIRED);
        assertThat(alerts).contains("REFUND_INVARIANT");
    }
}
```

Use the shared `TestAlertSink` fixture for `alerts` in these tests.

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=RefundServiceTest test`
Expected: FAIL with missing service.

- [ ] **Step 3: Implement refund handling**

Initiate under `lock:order_item:{itemId}`, apply the cooldown, CAS-deduct both quantity and amount, insert `t_refund_order` with a server-generated `refundId`, move the order to `REFUNDING`, and enqueue a `REFUND` outbox task. Settlement is webhook-driven; a duplicate callback is idempotent. Retryable failures reopen the outbox row; non-retryable rejections and exhaustion become `REFUND_MANUAL_REQUIRED`. Abnormal refunds are order-level and settle by amount only; a partial abnormal settlement becomes `REFUND_MANUAL_REQUIRED`.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=RefundServiceTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/service/RefundService.java src/main/java/com/resilientpay/payment/service/RefundCommand.java src/test/java/com/resilientpay/payment/service/RefundServiceTest.java
git commit -m "feat: add item and abnormal refund lifecycle"
```

---

### Task 19: Outbox processors for REFUND, STATUS_CHECK, and CLOSE_ORDER

**Files:**
- Create: `src/main/java/com/resilientpay/payment/service/OutboxService.java`
- Create: `src/main/java/com/resilientpay/payment/outbox/AfterCommitDispatcher.java`
- Create: `src/main/java/com/resilientpay/payment/outbox/OutboxSweeper.java`
- Create: `src/main/java/com/resilientpay/payment/outbox/CloseOrderProcessor.java`
- Create: `src/main/java/com/resilientpay/payment/outbox/InventoryCommandProcessor.java`
- Modify: `src/main/java/com/resilientpay/payment/persistence/repository/OutboxEventRepository.java`
- Test: `src/test/java/com/resilientpay/payment/outbox/OutboxProcessorTest.java`

**Interfaces:**
- Produces:
  - `OutboxService.enqueue(String aggregateType, long aggregateId, String taskType, Object payload, Instant nextRetryAt)`.
  - `AfterCommitDispatcher.dispatchAfterCommit(long outboxId)`.
  - `OutboxSweeper.sweep()` and `processOne(OutboxEventEntity)`.
  - `CloseOrderProcessor.process(OutboxEventEntity)`.
  - `InventoryCommandProcessor.sweep()` — processes due `PENDING` inventory commands with the same backoff.

- [ ] **Step 1: Write the failing test**

```java
class OutboxProcessorTest extends AbstractIntegrationTest {
    @Test void afterCommitSendsOnceAndMarksSent() {
        var id = outbox.enqueue("ORDER", 1, "REFUND", payload, now());
        dispatcher.dispatchAfterCommit(id);
        assertThat(outbox.get(id).status()).isEqualTo(SENT);
    }

    @Test void retryableFailureBacksOff() {
        gateway.scriptRefund(RETRYABLE_FAILURE);
        var id = outbox.enqueue("ORDER", 1, "REFUND", payload, now().minusSeconds(1));
        sweeper.sweep();
        var row = outbox.get(id);
        assertThat(row.status()).isEqualTo(PENDING);
        assertThat(row.retryCount()).isEqualTo(1);
        assertThat(row.nextRetryAt()).isAfter(now());
    }

    @Test void exhaustionDeadLettersByTaskType() {
        var refund = outbox.enqueue("ORDER", 1, "REFUND", payload, now().minusSeconds(1));
        var check = outbox.enqueue("ORDER", 1, "STATUS_CHECK", payload, now().minusSeconds(1));
        fixtures.markRetryCount(refund, 6); fixtures.markRetryCount(check, 6);
        sweeper.sweep();
        assertThat(outbox.get(refund).status()).isEqualTo(DEAD_LETTER);
        assertThat(outbox.get(check).status()).isEqualTo(DEAD_LETTER);
    }

    @Test void closeAlreadyPaidFeedsPaySuccessAndRefunds() {
        var order = closedOrder("A1");
        gateway.scriptClose(ALREADY_PAID, paidObservation("A1", "tx-A1", 12800));
        closeProcessor.process(outbox.closeFor("A1"));
        assertThat(orders.get("A1").status()).isEqualTo(ABNORMAL_REFUNDING);
    }

    @Test void closeNeedsQueryCallsStatusCheckFirst() {
        gateway.scriptClose(NEEDS_QUERY);
        gateway.script(UNPAID, "A1");
        closeProcessor.process(outbox.closeFor("A1"));
        assertThat(gateway.closeCalls()).isEqualTo(1);
        assertThat(gateway.queryCalls()).isGreaterThanOrEqualTo(1);
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=OutboxProcessorTest test`
Expected: FAIL with missing outbox components.

- [ ] **Step 3: Implement the outbox**

Persist tasks in the same transaction as the business change. `nextRetryAt` is computed with the injected `Clock`. After-commit dispatch attempts once; the sweeper processes due `PENDING` rows with `MAX_RETRY_COUNT = 6` and exponential backoff. On exhaustion, `REFUND` raises `REFUND_FAILED_EXHAUSTED`; `STATUS_CHECK` keeps the state and sets `need_reconcile`; `CLOSE_ORDER` sets `need_reconcile`, enqueues `STATUS_CHECK`, and raises P1. `CloseOrderProcessor` maps vendor codes via `JdPayCodeMapper`; `ALREADY_PAID` triggers a status query and feeds `PAY_SUCCESS`; `NEEDS_QUERY` queries first; ambiguous results never refund blindly. A confirmed close sets `gateway_closed = true`.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=OutboxProcessorTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/service/OutboxService.java src/main/java/com/resilientpay/payment/outbox src/test/java/com/resilientpay/payment/outbox/OutboxProcessorTest.java
git commit -m "feat: add outbox dispatch, sweep, and close-order processing"
```

---

### Task 20: Schedulers for stale orders, reservations, and duplicates

**Files:**
- Create: `src/main/java/com/resilientpay/payment/outbox/StalePaymentScanner.java`
- Create: `src/main/java/com/resilientpay/payment/service/ReservationReaper.java`
- Create: `src/main/java/com/resilientpay/payment/service/DuplicatePaymentReconciler.java`
- Test: `src/test/java/com/resilientpay/payment/outbox/SchedulerTest.java`

**Interfaces:**
- Produces:
  - `StalePaymentScanner.scan()` — selects `PAYING` orders past `payment_timeout`, fetches the observation, and invokes the pipeline.
  - `ReservationReaper.reap()` — releases orphan `RESERVED` rows whose order is terminal.
  - `DuplicatePaymentReconciler.scan()` — groups orders by `basket_id` and alerts when more than one is `PAID`.

- [ ] **Step 1: Write the failing test**

```java
class SchedulerTest extends AbstractIntegrationTest {
    @Test void stalePayingOrderExpiresWhenGatewaySaysUnpaid() {
        var order = payingOrderOlderThanTimeout("A1");
        gateway.script(UNPAID, "A1");
        scanner.scan();
        assertThat(orders.get("A1").status()).isEqualTo(EXPIRED);
    }

    @Test void reaperReleasesOrphanReservationsOnly() {
        var terminal = closedOrderWithOrphanReservation("A1");
        var active = payingOrderWithReservation("A2");
        reaper.reap();
        assertThat(inventory.hasOpenReservations(terminal.id())).isFalse();
        assertThat(inventory.hasOpenReservations(active.id())).isTrue();
    }

    @Test void duplicatePaidOrdersRaiseOneAlert() {
        paidOrder("A1", "basket-1");
        paidOrder("A2", "basket-1");
        reconciler.scan();
        assertThat(alerts).containsExactly("DUPLICATE_PAYMENT_BASKET:basket-1");
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=SchedulerTest test`
Expected: FAIL with missing schedulers.

- [ ] **Step 3: Implement the schedulers**

Use the injected `Clock`; no test waits on wall-clock time. The stale scanner scans `PAYING` only (not `PAY_FAILED`), queries the gateway outside the lock, and invokes `EXPIRE` or `STATUS_CHECK`. The reaper releases only reservations whose order is in a terminal state. The duplicate reconciler is the backstop for cross-order double collection; split payments are out of scope.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=SchedulerTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/outbox/StalePaymentScanner.java src/main/java/com/resilientpay/payment/service/ReservationReaper.java src/main/java/com/resilientpay/payment/service/DuplicatePaymentReconciler.java src/test/java/com/resilientpay/payment/outbox/SchedulerTest.java
git commit -m "feat: add stale scanner, reservation reaper, and duplicate reconciler"
```

---

### Task 21: Web authentication, rate limiting, and error envelope

**Files:**
- Create: `src/main/java/com/resilientpay/payment/web/AuthPrincipal.java`
- Create: `src/main/java/com/resilientpay/payment/security/TokenService.java`
- Create: `src/main/java/com/resilientpay/payment/web/AuthInterceptor.java`
- Create: `src/main/java/com/resilientpay/payment/web/RateLimitFilter.java`
- Create: `src/main/java/com/resilientpay/payment/web/ApiError.java`
- Create: `src/main/java/com/resilientpay/payment/web/GlobalExceptionHandler.java`
- Create: `src/main/java/com/resilientpay/payment/config/WebMvcConfig.java`
- Test: `src/test/java/com/resilientpay/payment/web/WebSecurityTest.java`

**Interfaces:**
- Produces:
  - `AuthPrincipal(String merchantId, String storeId, String terminalId, Set<String> scopes, boolean manager)`.
  - `TokenService.parsePos(String bearer)`, `parseOps(String bearer)`, `validateManager(String token, AuthPrincipal pos)`, `validateInternal(String token)`.
  - `AuthInterceptor` resolves POS/ops/internal credentials and enforces store/terminal binding.
  - `RateLimitFilter` with per-credential buckets.
  - `ApiError(String code, String message, String traceId, Map<String,Object> details)`.

- [ ] **Step 1: Write the failing test**

```java
@WebMvcTest(controllers = TestController.class)
@Import({AuthInterceptor.class, GlobalExceptionHandler.class, WebMvcConfig.class})
class WebSecurityTest {
    @Test void missingBearerIs401() throws Exception {
        mockMvc.perform(get("/api/v1/orders/A1")).andExpect(status().isUnauthorized());
    }

    @Test void storeMismatchIs403() throws Exception {
        mockMvc.perform(get("/api/v1/orders/A1")
                .header("Authorization", "Bearer pos-S002-T01"))
            .andExpect(status().isForbidden());
    }

    @Test void unknownFieldIs400() throws Exception { /* POST with extra JSON field */ }

    @Test void rateLimitIs429() throws Exception { /* exceed configured bucket */ }
}
```

Create a test-only `TestController` with one GET and one POST endpoint under `/api/v1`; it is not production code. Use a mocked `StringRedisTemplate` or an in-memory rate limiter in the `WebMvcTest`.

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=WebSecurityTest test`
Expected: FAIL with missing web security classes.

- [ ] **Step 3: Implement authentication and error handling**

Parse HMAC-signed compact tokens carrying `merchantId`, `storeId`, `terminalId`, `scopes`, `exp`, and a `manager` claim; tests use a `TokenService` fixture. Bind POS tokens to merchant/store/terminal and compare them with request DTOs and path resources. Manager scope requires `X-Manager-Override`. Internal endpoints require `X-Internal-Token` plus an allowlist. Return the `ApiError` envelope; map validation errors to `VALIDATION_ERROR`, access violations to 403/404, and unexpected failures to 500 without details. Rate-limit create/refund/force-close/cancel per credential and return `Retry-After`.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=WebSecurityTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/web/AuthPrincipal.java src/main/java/com/resilientpay/payment/web/AuthInterceptor.java src/main/java/com/resilientpay/payment/web/RateLimitFilter.java src/main/java/com/resilientpay/payment/web/ApiError.java src/main/java/com/resilientpay/payment/web/GlobalExceptionHandler.java src/main/java/com/resilientpay/payment/config/WebMvcConfig.java src/test/java/com/resilientpay/payment/web/WebSecurityTest.java
git commit -m "feat: add API authentication, rate limiting, and error envelope"
```

---

### Task 22: POS controllers

**Files:**
- Create: `src/main/java/com/resilientpay/payment/web/PosOrderController.java`
- Create: `src/main/java/com/resilientpay/payment/web/OrderQueryController.java`
- Create: `src/main/java/com/resilientpay/payment/web/dto/*.java`
- Test: `src/test/java/com/resilientpay/payment/web/PosOrderControllerTest.java`

**Interfaces:**
- Consumes: Tasks 15–18 services.
- Produces the POS endpoints in `docs/api.md` §3, with DTOs matching `docs/openapi.yaml`.

- [ ] **Step 1: Write the failing test**

```java
class PosOrderControllerTest extends AbstractIntegrationTest {
    @Test void createReadCancelFlow() throws Exception {
        var created = post("/api/v1/pos/orders", createBody("A1", "basket-1"), cashier())
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("PAYING")).andReturn();
        get("/api/v1/orders/A1", cashier()).andExpect(status().isOk());
        post("/api/v1/pos/orders/A1/cancel", cancelBody(), cashier())
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CLOSED"));
    }

    @Test void forceCloseWithoutManagerHeaderIs403() throws Exception {
        post("/api/v1/pos/orders/A1/force-close", forceBody(), cashier())
            .andExpect(status().isForbidden());
    }

    @Test void overRefundIs422() throws Exception { /* refund qty > refundable */ }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=PosOrderControllerTest test`
Expected: FAIL with 404 for the endpoints.

- [ ] **Step 3: Implement the controllers and DTOs**

Use explicit request/response records with validation annotations; do not bind entities. The server computes prices and refund amounts. Apply the auth principal to the service calls. Map domain exceptions to the error envelope.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=PosOrderControllerTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/web/PosOrderController.java src/main/java/com/resilientpay/payment/web/OrderQueryController.java src/main/java/com/resilientpay/payment/web/dto src/test/java/com/resilientpay/payment/web/PosOrderControllerTest.java
git commit -m "feat: add POS order and refund HTTP endpoints"
```

---

### Task 23: Webhook, internal, and demo controllers

**Files:**
- Create: `src/main/java/com/resilientpay/payment/web/WebhookController.java`
- Create: `src/main/java/com/resilientpay/payment/web/InternalController.java`
- Create: `src/main/java/com/resilientpay/payment/web/DemoController.java`
- Create: `src/main/java/com/resilientpay/payment/demo/DemoClock.java`
- Create: `src/main/java/com/resilientpay/payment/demo/DemoGatewayController.java`
- Test: `src/test/java/com/resilientpay/payment/web/WebhookControllerTest.java`
- Test: `src/test/java/com/resilientpay/payment/web/InternalControllerTest.java`

**Interfaces:**
- Produces the webhook, internal, and demo endpoints in `docs/api.md` §4–§5. Demo endpoints are conditional on `demo.enabled=true`.

- [ ] **Step 1: Write the failing test**

```java
class WebhookControllerTest extends AbstractIntegrationTest {
    @Test void invalidSignatureIs401() throws Exception {
        postRaw("/api/v1/webhooks/pay", signedPayload("A1"), "bad-signature")
            .andExpect(status().isUnauthorized());
    }

    @Test void validDuplicateCallbackReturns200AndChangesStateOnce() throws Exception {
        postRaw("/api/v1/webhooks/pay", signedPayload("A1"), validSignature())
            .andExpect(status().isOk());
        postRaw("/api/v1/webhooks/pay", signedPayload("A1"), validSignature())
            .andExpect(status().isOk());
        assertThat(orders.get("A1").status()).isEqualTo(PAID);
    }

    @Test void replayIs401() throws Exception { /* reuse timestamp+nonce */ }
}

class InternalControllerTest extends AbstractIntegrationTest {
    @Test void demoEndpointsAre404WithoutDemoProfile() throws Exception { /* default profile */ }

    @Test void internalEndpointsRequireToken() throws Exception {
        post("/api/v1/internal/orders/A1/status-check", null)
            .andExpect(status().isUnauthorized());
    }
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./mvnw -Dtest=WebhookControllerTest,InternalControllerTest test`
Expected: FAIL with 404 or missing security.

- [ ] **Step 3: Implement the controllers**

Read the raw body before JSON parsing for signature verification. Persist every validly signed callback in `t_webhook_callback` before dispatch. Duplicate callbacks return 200. Internal endpoints require the internal token; demo endpoints are `@Profile("demo")` and additionally require the internal token. Demo controls set the fake gateway mode and script order outcomes.

- [ ] **Step 4: Run it to verify it passes**

Run: `./mvnw -Dtest=WebhookControllerTest,InternalControllerTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/resilientpay/payment/web/WebhookController.java src/main/java/com/resilientpay/payment/web/InternalController.java src/main/java/com/resilientpay/payment/web/DemoController.java src/main/java/com/resilientpay/payment/demo src/test/java/com/resilientpay/payment/web/WebhookControllerTest.java src/test/java/com/resilientpay/payment/web/InternalControllerTest.java
git commit -m "feat: add webhook, internal, and demo endpoints"
```

---

### Task 24: End-to-end script, README, and final verification

**Files:**
- Create: `scripts/sign.sh`
- Create: `scripts/e2e.sh`
- Modify: `README.md`
- Test: run the script against the demo profile

**Interfaces:**
- `scripts/sign.sh <timestamp> <nonce> <body-file>` prints the signature using `DEMO_WEBHOOK_SECRET`.
- `scripts/e2e.sh` runs the scenarios in `docs/api.md` §7 and exits non-zero on the first failed assertion.

- [ ] **Step 1: Write the failing e2e harness**

Create `scripts/e2e.sh` with `set -euo pipefail`, a `curl` helper, and only the first scenario's assertions; end the script with `exit 1` so the first run is red.

- [ ] **Step 2: Run it to verify it fails**

```bash
docker compose up -d
./mvnw spring-boot:run -Dspring-boot.run.profiles=demo &
./scripts/e2e.sh
```
Expected: non-zero because the harness is intentionally incomplete.

- [ ] **Step 3: Implement the signing helper and complete the scenarios**

Create `scripts/sign.sh` (HMAC-SHA256 over `timestamp + "\n" + nonce + "\n" + rawBody` using `DEMO_WEBHOOK_SECRET`). Remove the forced `exit 1`. Add the remaining scenarios: lost callback and late payment, partial refund, gateway outage and force close, and the ten illegal calls. The script asserts HTTP status and JSON fields and uses unique `orderNo`/`basketId` per run. Update `README.md` with build, run, demo profile, API docs, and e2e instructions.

- [ ] **Step 4: Run it to verify it passes**

```bash
./mvnw verify
./scripts/e2e.sh
```
Expected: all tests pass and the script exits 0.

- [ ] **Step 5: Commit**

```bash
git add scripts README.md
git commit -m "test: add end-to-end demo script and run instructions"
```

---

## Self-Review

**Spec coverage**

- Rules 1–11: Task 3 and Task 16.
- Rules 12–15: Task 4 and Task 18.
- Rule 16 and reconciliation: Task 4 and Task 17.
- Five-layer pipeline: Tasks 9, 10, 14.
- Webhook security: Task 10 and Task 23.
- Outbox channels and exhaustion: Task 19.
- Stale scanner and duplicate reconciliation: Task 20.
- Inventory store pool, physical priority, and online shortfall: Task 12.
- Close-order system cleanup and vendor code mapping: Tasks 11 and 19.
- Basket guard and no same-order retry: Tasks 6, 8, 15.
- API contract and error model: Tasks 21–23.
- Illegal-call controls: Tasks 21–23 and the e2e script in Task 24.
- End-to-end verification: Task 24.

**Type consistency**

- `OrderState`, `OrderEvent`, `TransitionOutcome`, `TransitionKind`, `ActionType` are defined once in Tasks 2–3 and used consistently.
- `OrderSnapshot`, `RefundSnapshot`, `GatewayObservation`, and `TransitionContext` are defined in Task 2 and consumed by Tasks 3–20.
- `GatewayCloseResult` and `CloseOutcome` are defined in Task 11 and consumed by Task 19.
- `AuthPrincipal` is defined in Task 21 and consumed by Tasks 22–23.

**Review Focus mapped to tests**

- Duplicate TxID handling: Task 16.
- Signature/replay/nonce: Tasks 10 and 23.
- Over-refund and invariants: Task 18.
- Close ambiguity and `ALREADY_PAID`: Tasks 11 and 19.
- Tenant/privilege boundaries: Tasks 21 and 22.
