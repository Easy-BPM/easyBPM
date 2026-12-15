# Inclusive Gateway #103 — M1 execution foundation

Status: READY FOR IMPLEMENTATION; scope approved by root. Source: [#103](https://github.com/Easy-BPM/easyBPM/issues/103). Full feature contract: [Inclusive Gateway specification](inclusive-gateway-spec.md). M1 is an internal foundation milestone; its PR references #103 and does not close the issue. [Event-based #104](https://github.com/Easy-BPM/easyBPM/issues/104) follows completion of the entire Inclusive feature.

## Purpose and scope

Persist a marking that preserves execution occurrences and incoming-flow identity, and provide pure OR split and join decision logic against that marking. The existing distinct currentNode projection cannot represent this information. This milestone creates a testable foundation while leaving production process execution on the legacy model.

Included: additive Flyway V50 after confirming availability, internal execution model discriminator, durable token/transition store, transaction/idempotency primitives, pure split resolver and join reachability decision, PostgreSQL tests and migration evidence. Excluded: changing process starts, invoking the ledger from production handlers, creating downstream tasks/jobs, changing callbacks, enabling complete OR, API switches, operator flags, frontend changes and Event-based Gateway behavior.

## Business and compatibility rules

- M1-BR-1: Persisted existing instances and ordinary new instances have executionModelVersion=1. The field is excluded from API JSON (`@JsonIgnore`) and is not client writable.
- M1-BR-2: Only tests may create NEW model-2 instances during this milestone. Ledger operations require a model-2 instance and reject model 1 before state mutation. No conversion or inferred backfill from currentNode is permitted.
- M1-BR-3: Token occurrence, process instance, scope and incoming sequence-flow identity remain distinct. Same-node tokens must not collapse. Terminal consumed/cancelled occurrences cannot be reused as fresh arrivals.
- M1-BR-4: A transition has stable idempotency identity within its owning instance. Retrying the same transition produces the original result without duplicate token effects. Conflicting reuse fails atomically. No token or transition may cross process/scope ownership.
- M1-BR-5: All marking mutations are transactional and serialized consistently with process-instance locking. Concurrent transitions cannot consume the same token twice; rollback leaves no partial marking or committed transition result.
- M1-BR-6: Pure routing logic performs no external work and cannot activate production paths. It evaluates all nondefault outgoing conditions, includes unconditional nondefault flows, uses a referenced default only when none match, ignores its condition, and fails safely on no route or expression error without partial selection.
- M1-BR-7: Pure join decisions use the current durable marking and graph reachability. At least one incoming token must exist; a currently unmarked incoming flow that can still receive a token along an active path avoiding the join prevents firing. Do not count all statically incoming branches or assume a paired structured split. Do not predict future branch selection from mutable variables.
- M1-BR-8: An enabled firing selects one token per marked incoming flow; surplus tokens remain available for a later firing. Repeated loop occurrences and different scopes remain distinct. The pure result describes a decision; it does not itself create tasks or complete the process.

- M1-BR-9: The ledger must additionally provide an atomic join-firing operation. Under the process-instance lock it reloads the owning scope's current marking, applies the pure readiness decision, consumes one token per marked incoming flow, produces the selected outgoing token occurrences and records the successful transition/idempotency result in one transaction. A caller's earlier snapshot or agreement to acquire locks is insufficient. This internal operation creates token rows only; production downstream tasks/jobs and feature activation remain excluded.
- M1-BR-10: A waiting result does not permanently reserve/cache its transition UUID. The same UUID may become eligible and fire after the marking changes, until its first successful firing. After success, the same request fingerprint returns the original result/token IDs without another mutation; reuse with a different fingerprint fails as a conflict. State rollback cannot leave a reserved UUID that suppresses a later legitimate firing.

## Contracts and failure behavior

No public REST/API/DTO change is authorized. Preserve currentNode, status and existing process execution behavior. The developer owns internal types/schema naming; they must expose observable occurrence identity, ownership, lifecycle and transition outcomes sufficient for the rules above. PostgreSQL is authoritative. Unique constraints and indexes enforce ownership/idempotency and support active-marking reads. Process/scope composite foreign keys must prevent a token or transition from referring to a scope belonging to another process, including direct invalid persistence attempts. Deletion must not orphan foundation rows. Graph membership, scope ownership and incoming/outgoing sequence-flow IDs are validated before an operation is admitted; invalid inputs cannot create a misleading marking or idempotency result.

Add V50 only if it is the next available migration; never modify applied versions. Existing data receives model 1 without manufacturing tokens. A default protects subsequent legacy inserts. Migration rollback/failure must not corrupt existing instances. Public JSON omission and normal-start defaults require explicit tests.

Errors must distinguish unsupported execution model, invalid ownership/state, duplicate/conflicting transition and invalid routing inputs using bounded platform-owned diagnostics. Do not expose raw expressions, variables or database exception text. A failure commits no partial token changes. Existing authentication/authorization remains unchanged because there is no new public operation.

## Acceptance matrix

| ID | Given / When / Then | Required evidence |
| --- | --- | --- |
| M1-AC-1 | Given populated old data, V50 upgrades successfully, preserves rows and assigns model 1; ordinary new instances remain model 1 and version is absent from public JSON. | PostgreSQL populated migration, model/default and serialization tests. |
| M1-AC-2 | Given a model-1 instance, every internal ledger mutation rejects before writing; a newly constructed model-2 test instance supports durable occurrences without changing current production execution. | Actual PostgreSQL guard tests, no partial rows, unchanged start regression. |
| M1-AC-3 | Given multiple tokens at the same node, on distinct incoming flows or in different scopes, persisted identities/multiplicity survive reload and cannot be consumed across owners. | PostgreSQL reload, ownership and surplus-token tests. |
| M1-AC-4 | Given identical, conflicting or concurrent transition attempts, identical successful retry returns original result/token IDs, conflicts fail, competing consumption commits once and rollback leaves no partial state. Atomic join firing locks the process and reloads marking before deciding/consuming/producing/recording. A waiting attempt may reuse its UUID after marking changes and fire once; waiting creates no permanent reservation. | PostgreSQL barrier/concurrency and explicit rollback tests, including persisted join race, waiting-then-ready same-UUID retry, successful replay and changed-fingerprint conflict; composite-FK ownership rejection. |
| M1-AC-5 | Given zero/one/many matching conditions and an optional default, the pure resolver returns exactly the permitted flow set; invalid expression/default/no-route yields a controlled atomic failure. | Unit matrix with unconditional/default and malformed-reference cases. |
| M1-AC-6 | Given active/inactive paths, cycles, nested/unstructured topology, a branch ending elsewhere and surplus arrivals, pure join readiness follows current-marking reachability without deadlock from inactive paths or premature firing. | Graph/marking fixtures and persisted-marking reconstruction tests. |
| M1-AC-7 | Given deletion, restart-like reads and existing runtime fixtures, foundation data cleans up correctly and legacy execution/authorization contracts remain unchanged. | Cleanup/reload and affected backend/worker regressions; no production wiring or UI changes. |
| M1-AC-8 | Affected checks pass and independent QA reviews the exact M1 diff with no blocking defect; the handoff explicitly states that #103 remains incomplete. | Full affected backend/worker checks, AC evidence and independent verdict. |

## Handoff and subsequent activation

Owner: easybpm_developer (`inclusive_foundation`); reviewer: independent easybpm_qa. Root-approved assumptions: production remains model 1 in M1, no operator activation mechanism is added, and no existing active state is converted. No unresolved business question blocks M1.

M2 must carry occurrence identity through human task completion, worker result identities, message/timer subscriptions, call-activity returns, error paths, retries and stop/move/delete. It must reevaluate waiting joins after all relevant marking changes, including disappearance of a reachable branch. M3 closes XML/default-flow and Modeler contracts; activation of new model-2 starts may wait until both milestones are complete. None of M1's pure decisions or database rows alone is proof that production OR joins work.
