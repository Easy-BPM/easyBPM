# Inclusive Gateway #103 — M1 implementation evidence

Status: implementation complete; independent review pending. Source issue: [#103](https://github.com/Easy-BPM/easyBPM/issues/103). M1 is a dormant execution foundation and does not complete or close #103.

## Delivered

- Added V50 with durable execution tokens and transition records, process/scope ownership constraints, lifecycle state, and supporting indexes.
- Added an internal execution-model version that defaults existing and ordinary new instances to version 1 and is omitted from API JSON.
- Added transaction-guarded token initialization, advancement, cancellation, and inclusive join firing with stable replay results, conflict detection, process locking, and rollback safety.
- Added pure inclusive split selection and nonlocal join-readiness decisions that preserve occurrence and incoming-flow identity.
- Added compatibility, routing, marking, populated-database migration, concurrency, replay, ownership, deletion, and rollback tests.

## M1 acceptance evidence

| Acceptance criteria | Evidence |
| --- | --- |
| M1-AC-1 — migration, legacy default, API compatibility | `ExecutionModelCompatibilityTest`; populated PostgreSQL migration coverage in `ExecutionTokenLedgerIntegrationTest` |
| M1-AC-2 — legacy-model writes are rejected; model 2 is test-only | Model guard and no-partial-write assertions in `ExecutionTokenLedgerIntegrationTest` |
| M1-AC-3 — occurrence identity, multiplicity, ownership | PostgreSQL reload, same-node multiplicity, cross-process ownership and composite foreign-key coverage |
| M1-AC-4 — atomicity, idempotency, conflicts, concurrency | PostgreSQL competing-transition/join tests, waiting-then-ready UUID reuse, stable output IDs, rollback and conflict assertions |
| M1-AC-5 — inclusive split behavior | `InclusiveSplitTest` |
| M1-AC-6 — marking and nonlocal join readiness | `InclusiveMarkingTest` plus persisted-marking scenarios in `ExecutionTokenLedgerIntegrationTest` |
| M1-AC-7 — cleanup and legacy compatibility | Delete cascade, reload/replay checks, model compatibility tests; no production execution wiring was changed |
| M1-AC-8 — checks and independent review | Targeted check is green; independent review and full affected backend/worker baseline are pending |

## Validation recorded before commit

- Clean targeted Gradle rerun: **10 XML tests passed, 0 failed, 0 errors, 0 skipped**.
- The run included actual PostgreSQL migration from populated V49 state through V50 and integration checks for concurrency, ownership, rollback, replay, waiting join reevaluation, and cleanup.
- `git diff --check` passed.
- Independent QA has not yet issued a verdict; full backend/worker checks remain required before the human-review handoff.

## Explicit limits

This source does not activate OR execution for production instances. Process starts, handlers, worker callbacks, message/timer paths, task creation, and the Modeler remain unchanged. Full #103 remains open for runtime propagation/activation and Modeler/XML completion. Event-based Gateway #104 is a separate subsequent delivery.
