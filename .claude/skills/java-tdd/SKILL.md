---
name: java-tdd
description: Use when writing or modifying Java tests, or implementing Java features test-first. Enforces a red-green-refactor workflow, JUnit 5 + Mockito + AssertJ conventions, and Given-When-Then test structure.
---

# Java TDD

## The iron law

No production code without a failing test first. If implementation code was written before its
test, delete it and restart from the test. Do not keep it as a reference, adapt it, or backfill
tests around it.

## Workflow: four phases, no skipped steps

### Phase 1 — Scenario breakdown (no code)

For a new requirement, list the core scenarios, boundary conditions (zero, negative, null,
limits), and error branches. Wait for the human partner to confirm the list before writing
anything.

### Phase 2 — Red (tests only)

Change only files under `src/test/java`. Do not create or modify `src/main/java` in this phase,
even if the implementation seems obvious.

- Write one focused test per behaviour.
- Run it and confirm it fails for the expected reason (missing behaviour, not a typo).
- A test that passes immediately is testing existing behaviour; fix the test.
- A test that errors for an unrelated reason is not a valid red; fix the error and re-run.

### Phase 3 — Green (implementation only after explicit instruction)

Start implementation only when the human partner explicitly says to start (for example,
"开始实现"). Write the minimum production code that makes the failing tests pass.

- Never change a test's assertions or logic to accommodate the implementation.
- If a test is wrong, stop and raise it with the human partner instead of editing it.
- Run the focused test, then the project's full suite. A green focused test is not a green
  suite.

### Phase 4 — Refactor

Only after the suite is green: remove duplication, extract helpers, improve names. Keep every
test passing. Do not add behaviour in this phase.

## Java test stack

- **Framework:** JUnit 5 (`org.junit.jupiter.api.*`). Never use JUnit 4 annotations such as
  `org.junit.Test`.
- **Mock isolation:** Mockito with `@ExtendWith(MockitoExtension.class)`, `@Mock`, and
  `@InjectMocks` to isolate database mappers/repositories, Redis, and external HTTP clients such
  as payment gateways.
- **Assertions:** AssertJ (`org.assertj.core.api.Assertions.assertThat`) with fluent assertions.
- **Money:** When money is `BigDecimal`, compare with `isEqualByComparingTo()`, never
  `isEqualTo()`. When a project stores money as integer minor units, follow the project's own
  convention.
- **Speed:** Pure unit tests must not use `@SpringBootTest`; they should run without a Spring
  container in milliseconds. Integration tests may use `@SpringBootTest` and real dependencies
  (for example Testcontainers).

## Test readability

- **Names:** use `should[ExpectedResult]When[Condition]`, for example
  `shouldThrowExceptionWhenAmountIsNegative`.
- **Description:** every test carries `@DisplayName("...")` with a concise Chinese description
  of the business scenario.
- **Structure:** follow Given / When / Then inside every test, with blank lines between the
  three blocks.
- **Intent:** each test asserts one behaviour. Split a test whose name contains "and".

## Project precedence

Project-level instructions and existing test conventions override this skill. In particular,
do not retrofit a project that already has a deliberate convention. Follow the repository's
`CLAUDE.md` when it specifies:

- a different test-naming scheme (for example `ruleNN_` / `invN_` prefixes for traceability);
- English-only test text instead of Chinese `@DisplayName`;
- integration tests with Testcontainers as the primary service-level test style;
- integer minor-unit money instead of `BigDecimal`.

## Completion checklist

- [ ] Every new behaviour has a test that failed before the implementation.
- [ ] Each test failed for the expected reason.
- [ ] Implementation is the minimum needed to pass.
- [ ] No test assertion or test logic was changed to fit the implementation.
- [ ] Focused tests and the full project suite pass.
- [ ] Output is free of unexpected errors or warnings.
- [ ] Boundaries and error branches are covered.
