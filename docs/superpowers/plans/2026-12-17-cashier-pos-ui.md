# Cashier POS UI Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add a demo-only cashier POS page and supporting demo endpoints so a reviewer can verify order creation, payment, refund, callbacks, and outbox writes from a browser.

**Architecture:** Serve static HTML/CSS/JS from `payment-service` with no build step. Add a `@Profile("demo")` controller under `/api/v1/demo/cashier/` for session bootstrap, payment/refund callback simulation, and read-only outbox/audit trace. Normal POS actions still use the existing authenticated REST APIs; business changes still go through `PaymentService`, `RefundService`, and `PaymentPipeline`.

**Tech Stack:** Java 21, Spring Boot 3.3.5, JUnit 5, AssertJ, MockMvc, Testcontainers (MySQL + Redis), vanilla JavaScript, vendored MIT `qrcode-generator` 1.4.4.

**Spec:** [`docs/superpowers/specs/2026-12-17-cashier-pos-ui-design.md`](../specs/2026-12-17-cashier-pos-ui-design.md)

## Global Constraints

- Only the `demo` Spring profile may expose `/api/v1/demo/cashier/**`; production paths, FSM, refund invariants, and existing API behavior do not change.
- `AuthInterceptor` skips bearer authentication for `/api/v1/demo/` only when the `demo` profile is active; outside `demo`, normal bearer auth applies and no demo handler exists.
- Demo simulation uses the order's stored `channelMerchantId`, `channelTxId`, currency, order amount, and refund row amount; the browser cannot supply amounts or merchants.
- Demo payment/refund simulation stores a callback row and dispatches through `PaymentService` / `RefundService`, matching `WebhookController` behavior.
- No CDN at runtime; all static assets are bundled under `payment-service/src/main/resources/static`.
- UI copy, code comments, docs, and commit messages are English.
- Java tests use Given / When / Then, behaviour names, JUnit 5, MockMvc, AssertJ; Testcontainers integration tests extend `AbstractIntegrationTest`.
- TDD: write failing test first, confirm failure for the expected reason, then minimum production code. In the test phase only touch `src/test/java`; production files are created in the implementation step of each task.
- Money is `long amountMinor`; no floating point.

## Scenarios, Boundaries, and Error Branches

### Scenarios

1. **Cashier session**: POST `/api/v1/demo/cashier/session` with store/terminal returns a POS token and seeds `SKU-1` inventory for that store. The token can create a POS order through the existing endpoint.
2. **Cashier order and payment**: create order via page → `PAYING` + QR/amount/countdown → simulate `PAY_SUCCESS` → `PAID`; simulate `PAY_FAILED` → `PAY_FAILED`.
3. **Cashier refund**: after paid, initiate item refund (`202`, order `REFUNDING`, refund `IN_FLIGHT`, gateway outbox `REFUND` row) → simulate refund success → `PARTIAL_REFUNDED`/`FULL_REFUNDED`, refund `REFUND_SUCCESS`; simulate non-retryable failure → `REFUND_MANUAL_REQUIRED`, refund `REFUND_REJECTED`; simulate retryable failure → order stays `REFUNDING`, refund stays `IN_FLIGHT`.
4. **Outbox/audit trace**: demo trace endpoint returns this order's gateway outbox, audit outbox, audit log, and callbacks; after actions the rows are present and scoped to the order.
5. **Static page**: `/cashier.html` loads offline, renders QR from `payment.qrCode`, polls order/trace, and shows API errors.
6. **Unpaid close**: cancel button calls existing cancel endpoint and order becomes `CLOSED`.

### Boundaries

- Session fields: store/terminal non-blank, max 64; token expiry is one hour from injected `Clock`.
- Demo inventory seed is idempotent for `SKU-1` and sets `allocatedQty=1000`, holds/safety `0`.
- Refund amount is always computed by the existing refund endpoint; demo refund callback uses the stored refund row amount.
- Trace returns empty lists for a fresh order and only rows keyed to that order's internal id / callback `orderNo`.
- Existing refund cooldown and over-refund rules still apply through the normal endpoint.
- Demo profile bootstrap bypasses auth only on `/api/v1/demo/`; all `/api/v1/pos/**` and `/api/v1/orders/**` actions still require the session token.

### Error branches

- Missing/blank store or terminal on session → `400 VALIDATION_ERROR`.
- Non-demo profile: unauthenticated `/api/v1/demo/cashier/session` → `401 UNAUTHORIZED`; with a valid bearer token → `404 NOT_FOUND` (no handler).
- Unknown order on payment/refund simulation or trace → `404 NOT_FOUND`.
- Unknown refund id, or refund belonging to another order, on refund simulation → `400 VALIDATION_ERROR`.
- Invalid JSON/unknown field follows the existing `GlobalExceptionHandler` (`400 MALFORMED_JSON` / `VALIDATION_ERROR`).
- Page displays API error `message` for 4xx/5xx instead of failing silently; 401/404 on session shows a demo-profile notice.
- Existing FSM rejection behavior remains authoritative for contradictory actions (for example cancelling a paid order).

## File Structure

- Modify `payment-service/src/main/java/com/resilientpay/payment/web/AuthInterceptor.java` — demo-only path bypass.
- Create `payment-service/src/main/java/com/resilientpay/payment/web/DemoCashierController.java` — session, simulation, trace HTTP endpoints and request/response DTOs.
- Create `payment-service/src/main/java/com/resilientpay/payment/service/DemoCashierService.java` — callback simulation and trace queries; owns trace records.
- Create `payment-service/src/main/resources/static/cashier.html`, `cashier.css`, `cashier.js`, `qrcode.js` — cashier UI and offline QR rendering.
- Create `payment-service/src/test/java/com/resilientpay/payment/web/DemoCashierControllerTest.java` — demo-profile integration tests for all endpoints/static page.
- Create `payment-service/src/test/java/com/resilientpay/payment/web/DemoCashierNonDemoTest.java` — non-demo auth/404 behavior.
- Modify `README.md`, `docs/api.md` — document the demo cashier page and endpoints.

## Review Focus

1. **Demo isolation**: `/api/v1/demo/cashier/**` must be unreachable/unauthenticated only in `demo`; verify non-demo tests cover both 401 and 404.
2. **Trust boundary**: browser payloads must not control merchant, amount, or refund ownership; tests assert callback payloads use stored order/refund facts.
3. **Refund outbox visibility**: refund initiation must propagate the existing `REFUND` gateway outbox row into trace, and audit outbox/audit log must materialize; test asserts the trace after a real refund flow.
4. **Callback/outcome mapping**: demo payment/refund simulation must store callbacks and map `PROCESSED`/`ANOMALY`/`DUPLICATE` consistently with `WebhookController`; test failed and success paths plus unknown/foreign refund.
5. **Browser runtime**: page must work without CDN or build tooling and show backend errors; static smoke test plus manual flow covers asset loading and API paths.

---

### Task 1: Demo-only auth bypass and cashier session bootstrap

**Files:**
- Modify: `payment-service/src/main/java/com/resilientpay/payment/web/AuthInterceptor.java`
- Create: `payment-service/src/main/java/com/resilientpay/payment/web/DemoCashierController.java`
- Test: `payment-service/src/test/java/com/resilientpay/payment/web/DemoCashierControllerTest.java`
- Test: `payment-service/src/test/java/com/resilientpay/payment/web/DemoCashierNonDemoTest.java`

**Interfaces:**
- Consumes: `TokenService.issuePos(String merchantId, String storeId, String terminalId, Instant expiresAt)`, `StoreInventoryRepository.findByStoreIdAndSku`, `Clock`.
- Produces:
  - `AuthInterceptor(TokenService tokens, Environment environment)`.
  - `POST /api/v1/demo/cashier/session` request `{storeId, terminalId}` → `200 {"token","expiresAt","storeId","terminalId"}`.
  - Controller nested records `SessionRequest(@NotBlank @Size(max=64) String storeId, @NotBlank @Size(max=64) String terminalId)` and `SessionResponse(String token, Instant expiresAt, String storeId, String terminalId)`.

- [ ] **Step 1: Write the failing tests**

In `DemoCashierControllerTest` (`@AutoConfigureMockMvc`, `@ActiveProfiles("demo")`, `@TestPropertySource(properties = "security.rate-limit-requests=10000")`, extends `AbstractIntegrationTest`), add:

```java
@Test
void sessionIssuesPosTokenAndSeedsDemoInventory() throws Exception {
    // Given
    String store = "ST-" + shortId();

    // When
    MvcResult session = mockMvc.perform(
                    post("/api/v1/demo/cashier/session")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"storeId\":\"%s\",\"terminalId\":\"T01\"}".formatted(store)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.token").isNotEmpty())
            .andExpect(jsonPath("$.expiresAt").isNotEmpty())
            .andExpect(jsonPath("$.storeId").value(store))
            .andExpect(jsonPath("$.terminalId").value("T01"))
            .andReturn();

    // Then: token works and inventory was seeded
    String token = objectMapper.readTree(session.getResponse().getContentAsString())
            .get("token").asText();
    String orderNo = "POS-" + shortId();
    mockMvc.perform(post("/api/v1/pos/orders")
                    .header("Authorization", "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""
                            {"orderNo":"%s","storeId":"%s","terminalId":"T01",
                             "basketId":"basket-%s","currency":"CNY",
                             "items":[{"sku":"SKU-1","qty":2}]}
                            """.formatted(orderNo, store, orderNo)))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.amount.amountMinor").value(2000));
}

@Test
void sessionRejectsBlankStoreOrTerminal() throws Exception {
    mockMvc.perform(post("/api/v1/demo/cashier/session")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"storeId\":\"\",\"terminalId\":\"T01\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
}
```

In `DemoCashierNonDemoTest` (`@AutoConfigureMockMvc`, `@TestPropertySource(properties = "security.rate-limit-requests=10000")`, extends `AbstractIntegrationTest`), add:

```java
@Test
void unauthenticatedDemoRequestIs401WithoutDemoProfile() throws Exception {
    mockMvc.perform(post("/api/v1/demo/cashier/session")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"storeId\":\"S001\",\"terminalId\":\"T01\"}"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
}

@Test
void authenticatedDemoRequestIs404WithoutDemoProfile() throws Exception {
    String token = tokens.issuePos(null, "S001", "T01", Instant.now().plusSeconds(3600));
    mockMvc.perform(post("/api/v1/demo/cashier/session")
                    .header("Authorization", "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"storeId\":\"S001\",\"terminalId\":\"T01\"}"))
            .andExpect(status().isNotFound());
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `./mvnw -pl payment-service -Dtest=DemoCashierControllerTest,DemoCashierNonDemoTest test`
Expected: `DemoCashierControllerTest` fails with connection/404 or auth failure because no handler exists; `DemoCashierNonDemoTest` fails because expected 401/404 behavior is not yet wired (currently unauthenticated `/api/v1/demo/...` is 401 by existing interceptor, so the first non-demo test may pass; the demo tests must fail before implementation).

- [ ] **Step 3: Implement demo auth bypass and session endpoint**

Update `AuthInterceptor` constructor to inject `Environment`; before the webhook check, add:

```java
if (environment.acceptsProfiles(Profiles.of("demo"))
        && path.startsWith("/api/v1/demo/")) {
    return true;
}
```

Create `DemoCashierController` with `@RestController`, `@Profile("demo")`, `@RequestMapping("/api/v1/demo/cashier")`; inject `TokenService`, `StoreInventoryRepository`, `Clock`; implement `POST /session`:
- validate request DTO with `@Valid`;
- `Instant expiresAt = clock.instant().plus(Duration.ofHours(1));`
- `String token = tokens.issuePos(null, storeId, terminalId, expiresAt);`
- upsert `StoreInventoryEntity` for `(storeId, "SKU-1")` with `allocatedQty=1000`, `posHoldQty=0`, `onlineHoldQty=0`, `safetyStock=0`, then `saveAndFlush`;
- return `new SessionResponse(token, expiresAt, storeId, terminalId)`.

- [ ] **Step 4: Run tests to verify they pass**

Run: `./mvnw -pl payment-service -Dtest=DemoCashierControllerTest,DemoCashierNonDemoTest test`
Expected: PASS for all tests in both classes.

- [ ] **Step 5: Commit**

```bash
git add payment-service/src/main/java/com/resilientpay/payment/web/AuthInterceptor.java \
  payment-service/src/main/java/com/resilientpay/payment/web/DemoCashierController.java \
  payment-service/src/test/java/com/resilientpay/payment/web/DemoCashierControllerTest.java \
  payment-service/src/test/java/com/resilientpay/payment/web/DemoCashierNonDemoTest.java
git commit -m "feat: add demo cashier session bootstrap"
```

---

### Task 2: Demo payment success/failure simulation

**Files:**
- Create: `payment-service/src/main/java/com/resilientpay/payment/service/DemoCashierService.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/web/DemoCashierController.java`
- Test: `payment-service/src/test/java/com/resilientpay/payment/web/DemoCashierControllerTest.java`

**Interfaces:**
- Consumes: `OrderRepository.findByOrderNo`, `PaymentService.onPaySuccess/onPayFailed`, `WebhookCallbackService.store/markProcessed`, `ObjectMapper`, `Clock`.
- Produces:
  - `DemoCashierService(OrderRepository orders, RefundOrderRepository refunds, PaymentService payments, RefundService refundService, WebhookCallbackService callbacks, ObjectMapper objectMapper, Clock clock, JdbcTemplate jdbc)`.
  - `SimulationResult simulatePayment(String orderNo, boolean success)`.
  - `record SimulationResult(String orderNo, OrderState resultingStatus, boolean duplicate, String callbackId, String outcome)`.
  - `POST /api/v1/demo/cashier/orders/{orderNo}/pay-success` and `/pay-failed` → `200 SimulationResult`.

- [ ] **Step 1: Write the failing tests**

Add to `DemoCashierControllerTest` (helpers `startSession(store)` returning token, `createOrder(token, store, orderNo)`, `shortId()`, plus autowired `ObjectMapper`, `WebhookCallbackRepository callbacks`, `JdbcTemplate jdbc`):

```java
@Test
void simulatePaySuccessMovesOrderToPaidAndRecordsCallback() throws Exception {
    // Given
    String store = "ST-" + shortId();
    String token = startSession(store);
    String orderNo = "POS-" + shortId();
    createOrder(token, store, orderNo);

    // When
    mockMvc.perform(post("/api/v1/demo/cashier/orders/" + orderNo + "/pay-success"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.resultingStatus").value("PAID"))
            .andExpect(jsonPath("$.outcome").value("PROCESSED"));

    // Then
    mockMvc.perform(get("/api/v1/orders/" + orderNo)
                    .header("Authorization", "Bearer " + token))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("PAID"))
            .andExpect(jsonPath("$.paidAmount.amountMinor").value(2000));
    assertThat(callbacks.findByCallbackId(callbackIdForOrder(orderNo, "PROCESSED")))
            .isPresent();
}

@Test
void simulatePaySuccessUsesStoredOrderMerchantAndAmount() throws Exception {
    // Given
    String store = "ST-" + shortId();
    String token = startSession(store);
    String orderNo = "POS-" + shortId();
    createOrder(token, store, orderNo);

    // When
    mockMvc.perform(post("/api/v1/demo/cashier/orders/" + orderNo + "/pay-success"))
            .andExpect(status().isOk());

    // Then
    String raw = jdbc.queryForObject(
            """
            SELECT raw_payload FROM t_webhook_callback
             WHERE JSON_UNQUOTE(JSON_EXTRACT(raw_payload, '$.orderNo')) = ?
             ORDER BY id DESC LIMIT 1
            """, String.class, orderNo);
    assertThat(raw).contains("\"merchantId\":\"M001\"", "\"amountMinor\":2000");
}

@Test
void simulatePayFailedMovesOrderToPayFailed() throws Exception {
    // Given
    String store = "ST-" + shortId();
    String token = startSession(store);
    String orderNo = "POS-" + shortId();
    createOrder(token, store, orderNo);

    // When
    mockMvc.perform(post("/api/v1/demo/cashier/orders/" + orderNo + "/pay-failed"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.resultingStatus").value("PAY_FAILED"))
            .andExpect(jsonPath("$.outcome").value("PROCESSED"));

    // Then
    mockMvc.perform(get("/api/v1/orders/" + orderNo)
                    .header("Authorization", "Bearer " + token))
            .andExpect(jsonPath("$.status").value("PAY_FAILED"));
}

@Test
void simulatePaymentOnUnknownOrderIs404() throws Exception {
    mockMvc.perform(post("/api/v1/demo/cashier/orders/UNKNOWN/pay-success"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("NOT_FOUND"));
}
```

`callbackIdForOrder(String orderNo, String outcome)` queries `t_webhook_callback` by orderNo raw payload and expected outcome via `JdbcTemplate` (or assert raw payload/outcome directly if simpler).

- [ ] **Step 2: Run tests to verify they fail**

Run: `./mvnw -pl payment-service -Dtest=DemoCashierControllerTest#simulatePaySuccessMovesOrderToPaidAndRecordsCallback+simulatePayFailedMovesOrderToPayFailed+simulatePaySuccessUsesStoredOrderMerchantAndAmount+simulatePaymentOnUnknownOrderIs404 test`
Expected: FAIL (404/handler missing for `/api/v1/demo/cashier/orders/...`).

- [ ] **Step 3: Implement `DemoCashierService.simulatePayment` and controller endpoints**

Implementation rules:
- `requireOrder(orderNo)` loads via `orders.findByOrderNo` or throws `OrderNotFoundException`.
- Generate `eventId = "demo-" + UUID.randomUUID()`; build `PaymentEventPayload`:
  - success: `OrderEvent.PAY_SUCCESS`, `merchantId=order.getChannelMerchantId()`, `channelTxId=order.getChannelTxId()`, `paidAmount=new Money(order.getCurrency(), order.getOrderAmountMinor())`, `paidAt=clock.instant()`, `failureCode=null`;
  - failure: `OrderEvent.PAY_FAILED`, same merchant/order/tx, `paidAmount=null`, `paidAt=null`, `failureCode="DEMO_DECLINED"`.
- Serialize payload with `ObjectMapper`; call `callbacks.store(eventId, payload.eventType().name(), raw)`.
- Dispatch via `payments.onPaySuccess(payload)` or `onPayFailed(payload)`; map outcome exactly like `WebhookController.outcome`: reject or `TransitionKind.ANOMALY_ALERT` → `ANOMALY`, duplicate → `DUPLICATE`, else `PROCESSED`; catch `OrderNotFoundException` → `UNKNOWN_ORDER`, other `RuntimeException` → `DEFERRED`; always `callbacks.markProcessed(eventId, outcome)`.
- Return `new SimulationResult(orderNo, result.status(), result.duplicate(), eventId, outcome)`.
- Add controller endpoints `/orders/{orderNo}/pay-success` and `/pay-failed` returning `SimulationResult`.

- [ ] **Step 4: Run tests to verify they pass**

Run: `./mvnw -pl payment-service -Dtest=DemoCashierControllerTest test`
Expected: PASS (session + payment tests).

- [ ] **Step 5: Commit**

```bash
git add payment-service/src/main/java/com/resilientpay/payment/service/DemoCashierService.java \
  payment-service/src/main/java/com/resilientpay/payment/web/DemoCashierController.java \
  payment-service/src/test/java/com/resilientpay/payment/web/DemoCashierControllerTest.java
git commit -m "feat: add demo cashier payment simulation"
```

---

### Task 3: Demo refund callback simulation

**Files:**
- Modify: `payment-service/src/main/java/com/resilientpay/payment/service/DemoCashierService.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/web/DemoCashierController.java`
- Test: `payment-service/src/test/java/com/resilientpay/payment/web/DemoCashierControllerTest.java`

**Interfaces:**
- Consumes: `RefundOrderRepository.findByRefundId`, `RefundService.onRefundCallback`, `RefundOrderEntity.getAmountMinor`.
- Produces:
  - `SimulationResult simulateRefund(String orderNo, String refundId, boolean success, RefundFailureKind failureKind)`.
  - Controller DTOs `RefundSuccessRequest(@NotBlank String refundId)` and `RefundFailureRequest(@NotBlank String refundId, RefundFailureKind failureKind)`.
  - `POST /api/v1/demo/cashier/orders/{orderNo}/refund-success` → body `{refundId}`; `/refund-failed` → body `{refundId, failureKind}`.

- [ ] **Step 1: Write the failing tests**

Add to `DemoCashierControllerTest` with helper `PaidOrder paidOrder(String store)` (creates session + order qty 2, pay-success, reads itemId, returns fields) and `String initiateRefund(token, orderNo, itemId, qty)` (calls existing item-refund API, asserts 202, returns refundId):

```java
@Test
void simulateRefundSuccessSettlesRefundAndWritesRefundOutbox() throws Exception {
    // Given
    PaidOrder paid = paidOrder("ST-" + shortId());
    String refundId = initiateRefund(paid.token(), paid.orderNo(), paid.itemId(), 1);

    // When
    mockMvc.perform(post("/api/v1/demo/cashier/orders/" + paid.orderNo() + "/refund-success")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"refundId\":\"%s\"}".formatted(refundId)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.resultingStatus").value("PARTIAL_REFUNDED"))
            .andExpect(jsonPath("$.outcome").value("PROCESSED"));

    // Then
    mockMvc.perform(get("/api/v1/orders/" + paid.orderNo())
                    .header("Authorization", "Bearer " + paid.token()))
            .andExpect(jsonPath("$.status").value("PARTIAL_REFUNDED"))
            .andExpect(jsonPath("$.refunds[0].status").value("REFUND_SUCCESS"));
    assertThat(outboxRows(paid.orderNo()))
            .anySatisfy(row -> {
                assertThat(row).contains("REFUND", refundId);
            });
}

@Test
void simulateRefundNonRetryableFailureRequiresManualResolution() throws Exception {
    PaidOrder paid = paidOrder("ST-" + shortId());
    String refundId = initiateRefund(paid.token(), paid.orderNo(), paid.itemId(), 1);

    mockMvc.perform(post("/api/v1/demo/cashier/orders/" + paid.orderNo() + "/refund-failed")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"refundId\":\"%s\",\"failureKind\":\"NON_RETRYABLE\"}"
                            .formatted(refundId)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.resultingStatus").value("REFUND_MANUAL_REQUIRED"))
            .andExpect(jsonPath("$.outcome").value("PROCESSED"));

    mockMvc.perform(get("/api/v1/orders/" + paid.orderNo())
                    .header("Authorization", "Bearer " + paid.token()))
            .andExpect(jsonPath("$.status").value("REFUND_MANUAL_REQUIRED"))
            .andExpect(jsonPath("$.refunds[0].status").value("REFUND_REJECTED"));
}

@Test
void simulateRefundRetryableFailureKeepsOrderRefunding() throws Exception {
    PaidOrder paid = paidOrder("ST-" + shortId());
    String refundId = initiateRefund(paid.token(), paid.orderNo(), paid.itemId(), 1);

    mockMvc.perform(post("/api/v1/demo/cashier/orders/" + paid.orderNo() + "/refund-failed")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"refundId\":\"%s\",\"failureKind\":\"RETRYABLE\"}"
                            .formatted(refundId)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.resultingStatus").value("REFUNDING"));

    mockMvc.perform(get("/api/v1/orders/" + paid.orderNo())
                    .header("Authorization", "Bearer " + paid.token()))
            .andExpect(jsonPath("$.status").value("REFUNDING"))
            .andExpect(jsonPath("$.refunds[0].status").value("IN_FLIGHT"));
}

@Test
void simulateRefundRejectsUnknownOrForeignRefund() throws Exception {
    PaidOrder first = paidOrder("ST-" + shortId());
    PaidOrder second = paidOrder("ST-" + shortId());
    String firstRefund = initiateRefund(first.token(), first.orderNo(), first.itemId(), 1);

    mockMvc.perform(post("/api/v1/demo/cashier/orders/" + second.orderNo() + "/refund-success")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"refundId\":\"%s\"}".formatted(firstRefund)))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
}
```

Helpers use `JdbcTemplate` to assert gateway outbox row contains `taskType=REFUND` and `payload` includes refundId. The foreign-refund test also asserts `first` refund remains `IN_FLIGHT` after the rejected call.

- [ ] **Step 2: Run tests to verify they fail**

Run: `./mvnw -pl payment-service -Dtest=DemoCashierControllerTest#simulateRefund* test`
Expected: FAIL with 404 for refund simulation endpoints.

- [ ] **Step 3: Implement `DemoCashierService.simulateRefund` and controller endpoints**

In `simulateRefund`:
- `requireOrder(orderNo)` (404 if absent);
- find refund within `refunds.findByOrderId(order.getId())` matching `refundId`; if absent throw `new IllegalArgumentException("Unknown refund " + refundId + " for order " + orderNo)` (maps to 400);
- generate `eventId = "demo-" + UUID.randomUUID()`;
- success payload: `OrderEvent.REFUND_CALLBACK_SUCCESS`, `merchantId=order.getChannelMerchantId()`, `orderNo`, `refundId`, `settledAmount=new Money(order.getCurrency(), refund.getAmountMinor())`, `failureCode=null`, `settledAt=clock.instant()`, `failureKind=null`;
- failure payload: `OrderEvent.REFUND_CALLBACK_FAILED`, same merchant/order/refund, `settledAmount=null`, `settledAt=clock.instant()`, effective kind = `failureKind == null ? RefundFailureKind.NON_RETRYABLE : failureKind`, `failureCode = effective == RETRYABLE ? "DEMO_RETRYABLE" : "DEMO_NON_RETRYABLE"`, `failureKind=effective`;
- store callback, dispatch via `refundService.onRefundCallback(payload)`, map outcome using the same helper as Task 2, mark processed, return `SimulationResult`.
- Add controller DTOs/endpoints; default null `failureKind` in `/refund-failed` to `NON_RETRYABLE` (implementation may normalize in service).

- [ ] **Step 4: Run tests to verify they pass**

Run: `./mvnw -pl payment-service -Dtest=DemoCashierControllerTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add payment-service/src/main/java/com/resilientpay/payment/service/DemoCashierService.java \
  payment-service/src/main/java/com/resilientpay/payment/web/DemoCashierController.java \
  payment-service/src/test/java/com/resilientpay/payment/web/DemoCashierControllerTest.java
git commit -m "feat: add demo cashier refund simulation"
```

---

### Task 4: Demo trace endpoint for gateway outbox, audit, and callbacks

**Files:**
- Modify: `payment-service/src/main/java/com/resilientpay/payment/service/DemoCashierService.java`
- Modify: `payment-service/src/main/java/com/resilientpay/payment/web/DemoCashierController.java`
- Test: `payment-service/src/test/java/com/resilientpay/payment/web/DemoCashierControllerTest.java`

**Interfaces:**
- Consumes: `JdbcTemplate`, `OrderRepository.findByOrderNo`.
- Produces:
  - `OrderTrace trace(String orderNo)` on `DemoCashierService`.
  - `record OrderTrace(String orderNo, List<GatewayOutboxRow> gatewayOutbox, List<AuditOutboxRow> auditOutbox, List<AuditLogRow> auditLog, List<CallbackRow> callbacks)`.
  - `record GatewayOutboxRow(long id, String taskType, String status, int retryCount, String payload, String lastError, Instant createdAt, Instant updatedAt)`.
  - `record AuditOutboxRow(long id, String eventId, String eventType, String status, int retryCount, String payload, Instant createdAt, Instant updatedAt)`.
  - `record AuditLogRow(long id, String event, String fromState, String toState, String outcome, String actor, String detail, Instant createdAt)`.
  - `record CallbackRow(String callbackId, String eventType, String processingOutcome, Instant receivedAt)`.
  - `GET /api/v1/demo/cashier/orders/{orderNo}/trace` → `200 OrderTrace`; unknown order → `404`.

- [ ] **Step 1: Write the failing tests**

Add to `DemoCashierControllerTest`:

```java
@Test
void traceShowsOutboxAuditAndCallbacksForOrder() throws Exception {
    // Given
    PaidOrder paid = paidOrder("ST-" + shortId());
    String refundId = initiateRefund(paid.token(), paid.orderNo(), paid.itemId(), 1);
    mockMvc.perform(post("/api/v1/demo/cashier/orders/" + paid.orderNo() + "/refund-success")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"refundId\":\"%s\"}".formatted(refundId)))
            .andExpect(status().isOk());

    // When / Then
    mockMvc.perform(get("/api/v1/demo/cashier/orders/" + paid.orderNo() + "/trace"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.orderNo").value(paid.orderNo()))
            .andExpect(jsonPath("$.gatewayOutbox[0].taskType").value("REFUND"))
            .andExpect(jsonPath("$.gatewayOutbox[0].status").value("SENT"))
            .andExpect(jsonPath("$.gatewayOutbox[0].payload").value(containsString(refundId)))
            .andExpect(jsonPath("$.auditOutbox").isNotEmpty())
            .andExpect(jsonPath("$.auditLog").isNotEmpty())
            .andExpect(jsonPath("$.callbacks").isNotEmpty())
            .andExpect(jsonPath("$.callbacks[0].eventType").value("PAY_SUCCESS"))
            .andExpect(jsonPath("$.callbacks[0].processingOutcome").value("PROCESSED"));
}

@Test
void traceReturnsEmptyListsForNewOrder() throws Exception {
    String store = "ST-" + shortId();
    String token = startSession(store);
    String orderNo = "POS-" + shortId();
    createOrder(token, store, orderNo);

    mockMvc.perform(get("/api/v1/demo/cashier/orders/" + orderNo + "/trace"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.gatewayOutbox").isEmpty())
            .andExpect(jsonPath("$.auditOutbox").isEmpty())
            .andExpect(jsonPath("$.auditLog").isEmpty())
            .andExpect(jsonPath("$.callbacks").isEmpty());
}

@Test
void traceUnknownOrderIs404() throws Exception {
    mockMvc.perform(get("/api/v1/demo/cashier/orders/UNKNOWN/trace"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("NOT_FOUND"));
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `./mvnw -pl payment-service -Dtest=DemoCashierControllerTest#trace* test`
Expected: FAIL with 404 or missing handler for trace.

- [ ] **Step 3: Implement trace query and endpoint**

In `DemoCashierService.trace`:
- `OrderEntity order = requireOrder(orderNo); String aggregateId = Long.toString(order.getId());`
- Query gateway outbox:
  `SELECT id, task_type, status, retry_count, payload, last_error, created_at, updated_at FROM t_gateway_outbox WHERE aggregate_type='ORDER' AND aggregate_id=? ORDER BY id`
- Query audit outbox:
  `SELECT id, event_id, event_type, status, retry_count, payload, created_at, updated_at FROM t_audit_outbox WHERE aggregate_type='ORDER' AND aggregate_id=? ORDER BY id`
- Query audit log:
  `SELECT id, \`event\`, from_state, to_state, outcome, actor, detail, created_at FROM t_audit_log WHERE aggregate_type='ORDER' AND aggregate_id=? ORDER BY id`
- Query callbacks:
  `SELECT callback_id, event_type, processing_outcome, received_at FROM t_webhook_callback WHERE JSON_UNQUOTE(JSON_EXTRACT(raw_payload, '$.orderNo')) = ? ORDER BY id`
- Map rows with `JdbcTemplate.query(sql, (rs, rowNum) -> ...)`; convert timestamps via `rs.getTimestamp("...").toInstant()`; nullable fields may be null.
- Return `OrderTrace` with the four lists; expose `GET /orders/{orderNo}/trace` on controller.

- [ ] **Step 4: Run tests to verify they pass**

Run: `./mvnw -pl payment-service -Dtest=DemoCashierControllerTest test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add payment-service/src/main/java/com/resilientpay/payment/service/DemoCashierService.java \
  payment-service/src/main/java/com/resilientpay/payment/web/DemoCashierController.java \
  payment-service/src/test/java/com/resilientpay/payment/web/DemoCashierControllerTest.java
git commit -m "feat: add demo cashier order trace"
```

---

### Task 5: Static cashier page and offline QR rendering

**Files:**
- Create: `payment-service/src/main/resources/static/cashier.html`
- Create: `payment-service/src/main/resources/static/cashier.css`
- Create: `payment-service/src/main/resources/static/cashier.js`
- Create: `payment-service/src/main/resources/static/qrcode.js`
- Test: `payment-service/src/test/java/com/resilientpay/payment/web/DemoCashierControllerTest.java`

**Interfaces:**
- Consumes all endpoints from Tasks 1–4 plus existing POS endpoints:
  - `POST /api/v1/demo/cashier/session`
  - `POST /api/v1/pos/orders`
  - `GET /api/v1/orders/{orderNo}`
  - `POST /api/v1/pos/orders/{orderNo}/cancel`
  - `POST /api/v1/pos/orders/{orderNo}/items/{itemId}/refunds`
  - demo pay/refund simulation and trace endpoints.
- Produces browser page at `/cashier.html`; `qrcode.js` exposes global `qrcode(typeNumber, errorCorrectionLevel)`.

- [ ] **Step 1: Write the failing static smoke test**

Add to `DemoCashierControllerTest`:

```java
@Test
void cashierPageAndAssetsAreServed() throws Exception {
    mockMvc.perform(get("/cashier.html"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Cashier")))
            .andExpect(content().string(containsString("cashier.js")));
    mockMvc.perform(get("/cashier.js"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("/api/v1/demo/cashier/session")));
    mockMvc.perform(get("/qrcode.js"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("QR Code Generator")));
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./mvnw -pl payment-service -Dtest=DemoCashierControllerTest#cashierPageAndAssetsAreServed test`
Expected: FAIL with 404 for `/cashier.html`.

- [ ] **Step 3: Add static assets**

- Download/vendor MIT `qrcode-generator` 1.4.4:
  ```bash
  curl -fsSL https://cdn.jsdelivr.net/npm/qrcode-generator@1.4.4/qrcode.js \
    -o payment-service/src/main/resources/static/qrcode.js
  ```
  Keep the license header intact; no CDN reference at runtime.
- `cashier.html`: panels for Session (store/terminal inputs, default `S001`/`T01`, "Enter cashier"), Order (SKU default `SKU-1`, quantity, "Charge"), Live order (orderNo, amount in `¥` from minor units, status, QR container, raw QR text, countdown, Cancel, demo pay success/failed), Refund (items table with refund qty + "Refund"; refunds list with per-`IN_FLIGHT` refund demo success/failure controls and failure-kind select), Trace (four tables: gateway outbox, audit outbox, audit log, callbacks), and error/notice area. Load `qrcode.js`, `cashier.js`, `cashier.css` relative paths.
- `cashier.css`: readable POS layout, responsive two-column on wide screens, visible disabled states for unavailable actions.
- `cashier.js`:
  - State: `token`, `storeId`, `terminalId`, `orderNo`, `order`, `pollTimer`.
  - `api(path, options)` attaches `Authorization: Bearer <token>` when present, parses JSON body, throws `Error(body.message || "HTTP " + status)`; on 401/404 from session show "Start the app with the demo profile" notice.
  - `startSession()` posts `/api/v1/demo/cashier/session` with store/terminal, stores token, enables order panel.
  - `createOrder()` generates `POS-<epoch>-<random>` and `basket-<epoch>-<random>`, posts `/api/v1/pos/orders` with `storeId`, `terminalId`, `basketId`, `currency:"CNY"`, `items:[{sku,qty}]`; renders amount/orderNo; renders QR with `qrcode(0, "M")` (`addData(payment.qrCode)`, `make()`, inject `createSvgTag` into QR container), starts polling.
  - `refreshOrder()` GETs `/api/v1/orders/{orderNo}` and renders status, paid amount, items, refunds; toggles Cancel/pay demo buttons when `PAYING`, refund controls when `PAID`/`PARTIAL_REFUNDED`; updates countdown from `payment.expiresAt` (hide QR when not `PAYING`).
  - `cancelOrder()` posts cancel `{reason:"CUSTOMER_CHANGED_MIND"}`.
  - `simulatePayment(success)` posts pay-success/pay-failed then refreshes.
  - `initiateRefund(itemId, qty)` posts refund with `{qty, reason:"DEMO_REFUND", force:false}` then refreshes.
  - `simulateRefund(refundId, success, failureKind)` posts refund-success `{refundId}` or refund-failed `{refundId, failureKind}` then refreshes.
  - `refreshTrace()` GETs `/trace` and renders the four sections; called on the same polling interval (~1 second) when an order is active.
  - All buttons disable while a request is in flight; API errors appear in the notice area.

- [ ] **Step 4: Run test to verify it passes**

Run: `./mvnw -pl payment-service -Dtest=DemoCashierControllerTest#cashierPageAndAssetsAreServed test`
Expected: PASS.

- [ ] **Step 5: Manual browser verification**

Start deps/app:

```bash
docker compose up -d
./mvnw spring-boot:run -pl payment-service -Dspring-boot.run.profiles=demo
```

Open `http://localhost:8080/cashier.html` and verify:
1. Enter `S001` / `T01` → session succeeds; `SKU-1` qty 2 → Charge shows `¥20.00`, QR, `PAYING`.
2. Click "Demo: payment success" → status becomes `PAID`; Trace shows callback `PAY_SUCCESS` and audit rows.
3. Refund qty 1 → order `REFUNDING`, refund `IN_FLIGHT`, gateway outbox `REFUND`; click "Demo: refund success" → `PARTIAL_REFUNDED`, refund `REFUND_SUCCESS`.
4. New order → "Demo: payment failed" → `PAY_FAILED`; another new order → Cancel → `CLOSED`.
5. Start with "Demo: refund failed" on another paid order → `REFUND_MANUAL_REQUIRED` with `REFUND_REJECTED`.

- [ ] **Step 6: Commit**

```bash
git add payment-service/src/main/resources/static/cashier.html \
  payment-service/src/main/resources/static/cashier.css \
  payment-service/src/main/resources/static/cashier.js \
  payment-service/src/main/resources/static/qrcode.js \
  payment-service/src/test/java/com/resilientpay/payment/web/DemoCashierControllerTest.java
git commit -m "feat: add demo cashier POS page"
```

---

### Task 6: Documentation and full verification

**Files:**
- Modify: `README.md`
- Modify: `docs/api.md`

**Interfaces:**
- No new code interfaces.

- [ ] **Step 1: Update docs**

- `README.md`: add a "Cashier demo UI" subsection under Demo profile explaining `./mvnw spring-boot:run -pl payment-service -Dspring-boot.run.profiles=demo`, open `http://localhost:8080/cashier.html`, and the flow (session → order → payment → refund → trace).
- `docs/api.md`: add the demo cashier endpoints (`session`, `pay-success`, `pay-failed`, `refund-success`, `refund-failed`, `trace`) under the demo endpoints section with their request/response shapes and note they exist only in the `demo` profile and are unauthenticated only for `/api/v1/demo/cashier/**`.

- [ ] **Step 2: Run full automated verification**

Run:

```bash
./mvnw verify
```

Expected: all tests pass, including existing e2e-related integration tests and the new demo cashier tests.

- [ ] **Step 3: Optional scripted e2e regression**

With demo profile running:

```bash
./scripts/e2e.sh
```

Expected: `E2E PASS`.

- [ ] **Step 4: Commit**

```bash
git add README.md docs/api.md
git commit -m "docs: document demo cashier page and endpoints"
```

---

## Self-Review Notes

- Spec coverage: every goal in `2026-12-17-cashier-pos-ui-design.md` has a task: session/auth (Task 1), payment simulation (Task 2), refund simulation (Task 3), trace/outbox (Task 4), static page/QR (Task 5), documentation (Task 6).
- Review Focus items are pinned to tests: demo isolation (Task 1), trust boundary (Task 2), refund outbox (Task 3/4), callback outcomes/foreign refund (Task 3), static page runtime (Task 5).
- Type names are consistent across tasks: `SimulationResult`, `OrderTrace`, and trace row records are defined once in `DemoCashierService` and reused by controller/tests.
