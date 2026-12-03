# Independent QA — Trusted JVM Action runtime

Source: issue [#96](https://github.com/Easy-BPM/easyBPM/issues/96), epic #93, [PR #100](https://github.com/Easy-BPM/easyBPM/pull/100). Latest independent pass: 2026-12-02, exact commit **`22d882dbf2e6f1c4c3a9b26cbc88fa99268b5802`**, base `40179b64d`. Reviewed against [the approved specification](extensions-phase-3-spec.md), including durable-notification acknowledgement. The initial pass at `702f544f2` requested changes for BUG-2; this fresh pass confirms that correction and identifies BUG-3.

## Blocking finding

### BUG-3 — P2 — Malformed variable names bypass controlled runtime validation

Affected criterion: **AC-3**. Introduced by referenced-variable SQL filtering in the BUG-2 fix.

Variable-source names are checked for text, nonblank content and length, but not Unicode/PostgreSQL text compatibility. An actual Unicode NUL in the name passes `ExtensionRuntimeContract.snapshot(config, null, pinnedAction)`. The new `ExtensionInvocationStore.variableSnapshot(process, names)` then binds it as a PostgreSQL text parameter before normal missing-variable validation. PostgreSQL rejects that parameter with SQLState **22021**. The method catches only `JsonProcessingException`, and `ExtensionEntryService` handles only `ExtensionRuntimeException`, so this persistence error escapes the controlled invocation failure path.

Observed independent reproduction without changing application/test source:

1. A generated Java probe constructed a declared JSON input with `source=variable` and an exact name containing an actual NUL between `bad` and `name`. The compiled contract's structural snapshot validation **accepted** it.
2. An isolated PostgreSQL 16 database, using the application's JDBC driver, rejected the same prepared text parameter in `SELECT ?::text`: **PSQLException, SQLState 22021**.
3. Source review confirms that accepted name reaches the new `name IN (?)` query outside the caught JSON-read exception family. Before filtering, exact-map lookup instead produced a controlled missing-variable failure.

Expected: reject the invalid reference safely before SQL, with safe 422 deployment behavior and/or controlled INVALID_CONFIGURATION at execution. Actual: structural validation accepts the binding, then a raw persistence error can occur before the intended ledger outcome exists.

Pointers: `ExtensionRuntimeContract.kt` variable-source validation, `ExtensionInvocationStore.kt` filtered `variableSnapshot` query, and `ExtensionEntryService.kt` validation/query sequence. Required correction: bounded Unicode/PostgreSQL text validation for reference names, including NUL/unpaired surrogates, before SQL. Preserve valid exact names. Add deployment and defensive runtime regressions; do not broadly turn database outages into configuration errors.

## Resolved history

**BUG-2 is resolved at the reviewed revision.** The initial independent pass observed that `1e1000` passed compact validation, PostgreSQL expanded it to 1,001 digits, and Jackson's 1,000-character numeric reader could not reload the ledger. The fix rejects overlong normalized numeric tokens before persistence and checks both compact and numerically normalized aggregate byte budgets without allocating expanded strings. The precise reader explicitly retains the bounded limit. Numeric output violations receive the safe output code; aggregate excess remains PAYLOAD_LIMIT.

The fresh full suite independently executed all 14 contract/PostgreSQL invocation cases: positive/negative/fractional/scaled-zero boundaries, actual snapshot/result reload, recovery-style application, exact 256 KiB normalized arrays and one byte over, safe 422 handling and legacy binding behavior. A separate generated probe passed **135 scalar numeric shapes**, mixed UTF-8/floating-point/zero/exponent aggregate exact/one-over budgets and bounded-reader parsing. It compares against generated plain strings rather than copying the implementation formula.

The earlier JSONB NUL/surrogate/range/descriptor-metadata correction was present and re-inspected. BUG-3 concerns reference names omitted from the persisted snapshot and subsequently used as SQL parameters.

## Independent verification

On exact source `22d882dbf2e6f1c4c3a9b26cbc88fa99268b5802`, Java 21 and Docker PostgreSQL/RabbitMQ:

```text
./gradlew.bat test :extension-sdk:build :extension-example:build bootJar :worker:bootJar --rerun-tasks --console=plain
```

**BUILD SUCCESSFUL in 3m10s; all 29 tasks executed.** Fresh XML reports were independently inspected:

| Module | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| Backend | 586 | 0 | 0 | 5 |
| Worker | 18 | 0 | 0 | 0 |
| Extension SDK | 15 | 0 | 0 | 0 |
| External example | 1 | 0 | 0 | 0 |

The five disabled cases are pre-existing `WorkerIntegrationTest` scenarios, not passing tests. All new runtime tests executed, including actual PostgreSQL/RabbitMQ and installed-provider execution. The passing suite did not include BUG-3's malformed-reference regression.

The prior independent pass at `702f544f2` also passed Modeler lint, web/desktop builds, actual Chrome offline runtime-config preservation and external-classpath installation for both executable backend/worker JARs. Those frontend/installation paths were unchanged by this fix and were not redundantly rerun; fresh executable JARs were built above. The earlier full baseline had 581 backend tests with the same five skips.

All task-owned probe/smoke containers and application processes were removed afterward. Probe code remains only under ignored `.gradle`. QA changed no production/test source, created no commit and made no PR mutation. Parallel Client SDK issue #97 work is outside this review.

## Scope and limits

Reviewed the complete phase-3 change and numeric/query follow-up: SDK/discovery/example packaging; schema-1 compatibility; server-owned exact bindings; UUID/attempt/fence claims and application; manual retry/incidents/error boundaries; workspace-secret restrictions; runtime-off defaults; V49 upgrade/deletion; and narrow Modeler preservation.

Existing compiler/Gradle deprecation and bundle-size warnings are nonblocking. Functional durable-state tests do not certify power-loss/HA, capacity, cross-host clock skew or exactly-once external effects. Interactive Electron/installer packaging was not run. The real broker fixture disables local security; existing filter-chain regressions and source guard review provide separate authorization evidence, not an exhaustive phase-3 matrix. Generic Hibernate-backed variable-query precision remains a disclosed pre-existing limitation.

## Handoff

Next: `easybpm_developer` fixes **BUG-3** narrowly, retains its identifier and adds evidence, then returns a frozen revision for a **fresh independent QA pass**. Retest malformed reference Unicode at deployment/execution, valid exact-name binding, safe failure/no partial state, prior numeric boundaries and the affected full backend/worker baseline. Passing existing checks alone does not close BUG-3.

CHANGES_REQUESTED
