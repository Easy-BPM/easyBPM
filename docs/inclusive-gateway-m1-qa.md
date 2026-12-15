# Independent QA — Inclusive Gateway #103, M1 foundation

Reviewed source: `3fa3cd2d655558d882c5f0ff8059762255827746`, compared with `88552e275`, branch `codex/inclusive-gateway`. Source issue: [#103](https://github.com/Easy-BPM/easyBPM/issues/103). Contract: [M1 specification](inclusive-gateway-m1-spec.md). Review date: 2026-12-15.

## Findings

No unresolved blocking defect was confirmed in the completed M1 diff. QA edited no production or test source. In-progress review observations were addressed before the reviewed commit: operation-kind fingerprint separation, invalid graph/arrival rejection, PostgreSQL-compatible Unicode identifiers, graph-consistent join destinations and read-only terminal replay versus rejection of new terminal mutations.

This is an approval of the internal foundation only. Production starters and handlers remain on model 1; this change does not deliver executable full OR gateways, Modeler/default-flow authoring or Event-based Gateway #104. Issue #103 must remain open.

## Independent validation

With Java 21 and Docker, QA independently executed:

```text
./gradlew.bat test --rerun-tasks --console=plain '-Pkotlin.compiler.execution.strategy=in-process'
```

**BUILD SUCCESSFUL in 4m52s; all 33 tasks executed.** Fresh XML reports were independently inspected:

| Module | Tests | Failures | Errors | Skipped |
| --- | ---: | ---: | ---: | ---: |
| Backend | 602 | 0 | 0 | 6 |
| Worker | 19 | 0 | 0 | 0 |
| Extension SDK | 37 | 0 | 0 | 1 |
| Extension example | 1 | 0 | 0 | 0 |
| Action Pack tools | 5 | 0 | 0 | 0 |

Backend skips comprise five existing disabled worker scenarios and the opt-in TypeScript SDK fixture. The SDK skip is the existing host symbolic-link privilege case; Windows junction cases execute separately. Skips are not counted as passed tests. The new M1 tests actually executed: five marking tests, three split tests, one serialization/default test and one PostgreSQL integration test containing the migration, concurrency, rollback, ownership, replay and cleanup journeys.

## Acceptance evidence

| AC | Independent review and execution evidence |
| --- | --- |
| M1-AC-1 | The PostgreSQL fixture migrates to V49, inserts a legacy process, applies V50 and checks preserved legacy/new defaults of 1. Serialization tests confirm omission of the discriminator for both versions. Existing production start paths are unchanged; full legacy runtime regressions pass. |
| M1-AC-2 | Every mutation rejects model-1 instances before writes. Model 2 is constructed only in test fixtures; no production activation flag, REST switch, starter integration or backfill was added. |
| M1-AC-3 | UUID occurrences preserve same-node/incoming-flow multiplicity. Composite ownership FKs protect birth/source associations. Actual PostgreSQL cross-process consumption and transition-key misuse reject; reconstructed ledger reads retain the live marking and surplus occurrence. |
| M1-AC-4 | Process row locks serialize mutations. Successful transitions store normalized operation-specific request fingerprints and original output identities. Concurrent same-key join firing returns one new result and one replay; cross-owner key contention commits one owner only. Invalid mixed source consumption rolls back without changing the marking. Waiting attempts do not permanently reserve a successful transition; the same key fires after the upstream token disappears. |
| M1-AC-5 | Pure split tests exercise one/all/no matches, unconditional routes, referenced default and ignored default condition, invalid default and sanitized evaluator failure. Selection remains local and creates no production work. |
| M1-AC-6 | Marking tests cover reachable versus inactive incoming branches, branch completion elsewhere, same-flow surplus, cycles, cancelled tokens and an unstructured upstream WAITING position. Invalid positions, flows and duplicate occurrence IDs fail safely. PostgreSQL join firing reloads the marking under the process lock and atomically consumes the selected occurrences. |
| M1-AC-7 | Restart-like ledger reconstruction and cascade cleanup pass. Terminal successful replay is read-only; new terminal firing rejects. Backend/worker regression suites pass. Source review confirms no handler, callback, frontend or authorization behavior activation. |
| M1-AC-8 | Complete affected-module baseline and independent source review pass for the exact commit above. This report preserves the explicitly incomplete status of the full component. |

## Scope and limits

The process-instance ID is the current execution-scope boundary; Call Activity child instances remain separate processes. No new embedded-subprocess or multi-instance scope was introduced. The node-list projection is not used to reconstruct model-2 occurrences. The foundation does not schedule tasks/jobs, automatically wake production joins or carry occurrence identities through existing asynchronous interfaces; M2/M3 must implement and validate those contracts before activating corrected OR execution.

No frontend build was repeated because M1 changes no frontend or XML behavior. Existing compiler/Gradle deprecation and daemon memory-pressure warnings were nonblocking; the complete run finished successfully. Functional concurrency/rollback tests are not load or HA certification. No production deployment or merge was performed.

Next role: human reviewer for M1, followed by development of the remaining #103 milestones. Event-based Gateway #104 remains sequenced afterward.

APPROVED_FOR_HUMAN_REVIEW
