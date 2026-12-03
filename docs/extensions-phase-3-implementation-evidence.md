# Trusted JVM runtime — implementation evidence

Source [#96](https://github.com/Easy-BPM/easyBPM/issues/96), epic #93. Branch `codex/96-extension-runtime`, based on merged master `40179b64d`. Date: 2026-12-02. This document records implementation/testing, not independent QA approval.

## Delivered

- Standalone schema-2 JVM SPI with exact ServiceLoader packages, immutable discovery/validation, typed values and restricted execution context; schema-1 HTTP remains supported.
- Independent example module/JAR, Java/Kotlin consumers and a real external-classpath packaging smoke procedure.
- Server-owned deployment descriptor bindings and durable per-entry UUID invocation/attempt ledger in V49; transactional snapshots, DB-clock claims/deadlines, fencing, stored results, bounded scanners and manual incident retry.
- Actual worker execution with bounded concurrency, no unbounded admission queue, workspace-only declared secret references, safe reason codes and direct-secret output rejection.
- Atomic backend output application/advancement, safe incidents/error boundaries, stale legacy callback rejection and synchronous move/stop/delete invalidation. WAITING processes can be stopped as well as ACTIVE processes.
- Narrow Modeler import/export preservation/read-only guidance for JVM config, without generic JVM authoring or installation UI.

The runtime is disabled by default. No production enablement/deployment, published package registry, arbitrary executable upload, global payload-hardening implementation or Client SDK is included. #56 and operational/load validation remain production prerequisites.

## AC evidence

| AC | Evidence |
|---|---|
| AC-1 | SDK Java/Kotlin runtime tests, ServiceLoader failure isolation and independent example packaging/classloader test. Core/worker production dependency graphs do not include the example. |
| AC-2 | Exact package registry, executor/schema/API validation, fingerprint and coexistence/duplicate SDK checks; worker missing/mismatch tests; actual packaged backend and worker discovered the external JAR through PropertiesLauncher. |
| AC-3 | Contract tests cover UTF-8 byte boundaries, depth/cycles, strict types, JSONB Unicode/numeric compatibility, unsafe references and fingerprints. Actual worker tests cover workspace access, denial of undeclared/private secret use and direct secret canaries. Ledger/input binding and database output precision are tested directly; generic Hibernate-backed variable-query precision is a disclosed pre-existing limitation. |
| AC-4 | Real PostgreSQL/RabbitMQ process-API/worker tests execute installed example and test provider, apply typed output, safe failure/invalid output, timeout and an attached error boundary. The documented BPMN example is also executed through the real API/broker/worker path. |
| AC-5 | PostgreSQL CAS contention, stored-result replay, loop reentry UUID, expired claim/unknown outcome, pinned concurrent retry with one 409, stale fence rejection, rollback and move-away/back/WAITING stop/delete tests. Worker tests cover bounded capacity and uncertain result persistence without a second finish. Recovery tests reconstruct durable states rather than asserting orchestrator power-loss or external exactly-once guarantees. |
| AC-6 | Existing HTTP/phase-2 test suites remain in the full baseline. Runtime-off/malformed-notification worker tests and catalog/schema regressions pass. V49 upgrades a populated V48 database with active-entry uniqueness and cascading cleanup; the old DMN migration fixture remains explicitly scoped to V48. Actual Modeler browser test preserves unknown runtime config offline and leaves legacy assignment behavior intact. |
| AC-7 | SDK/example/backend/worker checks, Modeler lint/build/desktop preservation check, operator guide and diagrams are included. Independent final QA is pending; keep the PR in draft. |

## Validation and corrections

Java 21; Docker PostgreSQL 16 and RabbitMQ 3.13 containers were used for real integration checks. SDK tests: 15 passed. Example packaging test: one passed. The complete backend/worker run was repeated after correcting the legacy lock-lookup test expectation, scoping the previous DMN migration test to its intended V48 target, and verifying completed precision in historic variables rather than the emptied active-variable table.

Modeler `npm run lint`, `npm run build`, `npm run build:desktop` and `node tests/extensions-runtime-preservation-ui.mjs` passed. Chrome used the current bundled Playwright via `NODE_PATH`; an initial outdated bundle path was corrected. Existing large-bundle/compiler/Gradle deprecation warnings remain. Interactive Electron packaging was not tested.

`extension-example/test-classpath-install.ps1 -JavaHome <Java21>` passed for **both actual executable backend and worker JARs**. It verified the external example descriptor over loopback, using a dedicated PostgreSQL container and execution disabled. Its owned processes/container were cleaned up. The independent example's actual execution is covered separately by the broker integration tests.

Final command `./gradlew.bat test :extension-sdk:build :extension-example:build bootJar :worker:bootJar --console=plain` completed **BUILD SUCCESSFUL in 2m48s** after all corrections. Final XML reports: backend **581 tests, zero failures/errors, five pre-existing skips**; worker **18 tests, zero failures/errors/skips**; SDK **15 tests, zero failures/errors/skips**; external example **one test, passed**. No production edits followed this run. `git diff --cached --check` passed after whitespace normalization. Generated JARs, logs, build output and dependency directories are excluded from the commit.

## Independent QA status and limits

Independent QA inspected work in progress and confirmed JSONB-incompatible values/descriptor metadata needed prevalidation; fixes and tests were added. The coordinator also identified and fixed Modeler config loss. The implementation and QA agents reached their account usage limit before a final independent pass. The coordinator completed the remaining test corrections, stop-state regression, packaging smoke and documentation. **There is no final independent APPROVED_FOR_HUMAN_REVIEW verdict for phase 3.** Do not reuse phase-2 approval. A fresh review against AC-1 through AC-7 is required before taking the PR out of draft.

Remaining review should scrutinize transactional/fencing/incident-retry paths, deployment binding authorization and mapping atomicity, including malformed/stale requests. Generic process/catalog/incident authorization uses existing guards; the real runtime integration fixture disables security locally and is not evidence of end-user authorization on its own. Existing filter-chain regression tests remain in the baseline, but no new exhaustive phase-3 authorization matrix is claimed.

This is not a load/HA/capacity certification. Broker/backend/worker recovery is covered through durable-state/failure tests; no complete orchestration kill/restart matrix or cross-host clock-skew rehearsal was run. Direct JSONB precision tests do not imply that all pre-existing query/UI number rendering was fixed. Unknown external outcomes still require operator judgment and idempotency-aware retry.

## PR #100 independent-review follow-up — BUG-2

The independent review of commit `702f544f2` returned `CHANGES_REQUESTED` for BUG-2 (AC-3/AC-5): exponent-form numbers such as `1e1000` passed compact JSON checks, but PostgreSQL expanded them into tokens longer than Jackson's 1,000-character reader limit. Accepted snapshots/results could therefore fail after persistence or become unreadable during recovery. The original QA report remains unchanged; this section records developer remediation, not a fresh approval.

The fix retains bounded readers and rejects a numeric value before persistence when its normalized plain-number representation exceeds 1,000 characters, including sign/decimal characters. Length is calculated from the serialized numeric literal's precision/scale without allocating expanded strings. Both compact JSON and normalized numeric JSON must fit the existing value/snapshot/output byte budgets; arrays of valid exponent tokens cannot bypass those budgets and trigger the ledger's SQL size constraint. Numeric compatibility violations use `INVALID_CONFIGURATION` / `INVALID_OUTPUT`; aggregate size violations remain `PAYLOAD_LIMIT`.

The new runtime's precise reader explicitly retains the 1,000-character limit. Input binding queries only validated referenced variables, so unrelated legacy values are unaffected. An incompatible referenced legacy value becomes a controlled configuration failure. Oversized definition JSON numeric tokens return safe 422 responses instead of an unhandled read-constraint exception. No applied migration, frontend, standalone SDK or worker execution contract was changed.

Regression evidence includes positive/negative/fractional/scaled-zero boundaries; actual PostgreSQL snapshot/result reload and recovery-style application; safe rejection one character over; exact 256 KiB normalized exponent-array acceptance and one-byte-over rejection; output validation; and unrelated/bound legacy variable handling. Zero normalization and floating-point serialization are measured using the actual JSON representation rather than binary floating-point expansion.

- Targeted contract plus PostgreSQL invocation regression command passed **14 tests**, zero failures/errors, in 36 seconds.
- Final full command `./gradlew.bat test :extension-sdk:build :extension-example:build bootJar :worker:bootJar --console=plain` passed **BUILD SUCCESSFUL in 2m49s** after the final scalar/aggregate fix. Backend: **586 tests, zero failures/errors, five existing skips**. Worker: **18 tests, zero failures/errors/skips**. SDK: **15 tests, passed**. Independent example: **one test, passed**. These counts supersede the earlier implementation baseline above.
- `git diff --check` passed. Production/test source was frozen after this run; only this evidence entry was added afterward.

Next role: independent QA must review the final fix and issue a fresh verdict. No commit, push or pull-request update was performed by the implementation agent.

## PR #100 follow-up — BUG-3 source-variable Unicode

Independent review of `22d882dbf` confirmed that a variable-source name containing Unicode NUL or an unpaired surrogate could pass structural validation, then fail as a PostgreSQL text parameter in the new filtered binding query. This bypassed the controlled runtime failure path (BUG-3, AC-3).

The source-reference validator now applies the existing JSON/Unicode compatibility checks before a binding becomes a query parameter. The store also validates explicit source-name sets before flushing or executing JDBC. No database exceptions are broadly reclassified. Exact valid Unicode names, including Chinese text, accented characters, emoji and apostrophes, remain supported without normalization.

New PostgreSQL regressions prove deployment returns 422 `INVALID_CONFIGURATION`; a definition persisted by the previous binary records a safe failed invocation and WORKER incident; invalid names are rejected even for direct store calls; and valid Unicode names bind their exact numeric value. Unit coverage includes NUL, lone high/low surrogates and valid names at the existing length boundary.

Command `./gradlew.bat :test --tests com.easy.bpm.extensions.ExtensionRuntimeContractTest --tests com.easy.bpm.integration.ExtensionInvocationIntegrationTest --console=plain` completed **BUILD SUCCESSFUL in 1m5s: 17 tests, zero failures/errors/skips**. `git diff --check` passed. No SDK, worker protocol, frontend or migration change was needed. The complete affected baseline is handed to independent QA to avoid repeating the same full run twice; its fresh verdict remains required. No commit, push or PR mutation was performed by the implementation agent.
