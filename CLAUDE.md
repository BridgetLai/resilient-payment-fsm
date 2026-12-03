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
