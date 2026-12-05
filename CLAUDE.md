# Project Instructions

## Global context

- The primary scenario is offline in-store checkout.
- One store runs multiple POS terminals.
- A store can run online and offline business at the same time; inventory is shared across both.

## Business boundaries

Numbered, testable business invariants are in `docs/invariants.md` (`INV-1` … `INV-9`). Read them
before changing order, payment, refund, webhook, or inventory behaviour. Where they conflict with
`docs/spec.md`, `docs/invariants.md` wins. Deviations from the upstream spec and their rationale
are recorded in `docs/superpowers/specs/`.

## Scope

Online-order fulfilment, re-sourcing, substitution, and refunds are out of scope. This repository
produces only shortfall events and reconciliation data.

## TDD workflow

- Red-green-refactor: write the failing test first, confirm it fails for the expected reason,
  then write the minimum production code to pass. Refactor only while green.
- For a new feature, list the scenarios, boundaries, and error branches first and wait for
  confirmation before writing code.
- In the test phase, change only `src/test/java`. Do not create or modify `src/main/java`
  until the user says to start implementation.
- Never change a test's assertions or logic to make production code pass. Fix the code or ask.
- Use Given / When / Then inside each test and a name that states the behaviour.

Java test-stack details (JUnit 5, Mockito, AssertJ, etc.) live in the `java-tdd` skill.
Where the skill conflicts with this repository's existing conventions (Testcontainers
integration tests, long minor-unit money, rule/invariant test-name prefixes, English test
text), those existing conventions win.
