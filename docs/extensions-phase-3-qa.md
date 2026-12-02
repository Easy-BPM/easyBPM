# Independent QA — Trusted JVM Action runtime

Source: issue [#96](https://github.com/Easy-BPM/easyBPM/issues/96), epic #93, pull request [#100](https://github.com/Easy-BPM/easyBPM/pull/100). Reviewed 2026-12-02 against [the approved specification](extensions-phase-3-spec.md), including the durable-notification acknowledgement refinement. Reviewed commit **`702f544f2cf6d0c94f5300c3238c52a505e3672a`**, based on `40179b64d`. This is a fresh independent phase-3 review, not reuse of a prior phase approval.

## Findings

### BUG-2 — P2 — Accepted JSON numbers cannot be reloaded from the invocation ledger

Affected criteria: **AC-3, AC-5**. Blocking for the current bounded runtime contract.

`ExtensionJsonSupport.validate` accepts `BigDecimal("1e1000")`: its serialized representation is `1E+1000`, it fits the byte/depth/PostgreSQL numeric limits, and no validation error occurs. PostgreSQL JSONB normalizes that number to a 1,001-digit integer token. `ExtensionInvocationStore` reparses snapshot/result JSON using a copied ObjectMapper with precision flags, but retains Jackson's default 1,000-character numeric-token limit. That read throws `StreamConstraintsException`.

Observed reproduction, without changing application/test source:

1. A standalone Java probe against the compiled runtime helper and the application's Jackson 2.21.6 called `ExtensionJsonSupport.validate(DecimalNode(BigDecimal("1e1000")), 262144, mapper)`: **accepted**.
2. An isolated PostgreSQL 16 container executed `SELECT length(('1e1000'::jsonb)::text)` and the equivalent nested-object conversion: both returned **1001**.
3. Parsing the resulting numeric token using the same precision-enabled ObjectMapper configuration as the ledger raised **`Number value length (1001) exceeds the maximum allowed (1000)`**.

Expected: every accepted snapshot/result remains readable after the JSONB round trip, or is rejected with the predefined configuration/output validation code before persistence. Actual: an input snapshot can fail during the post-insert `get`; an accepted persisted success result can become unreadable to recovery/application. The existing regression suite does not cover exponent expansion at this boundary.

Diagnostic pointers: `extensions/runtime/ExtensionRuntimeContract.kt` (`ExtensionJsonSupport.validate`) and `extensions/runtime/ExtensionInvocationStore.kt` (precision-enabled mapper and row parsing).

Required fix: choose one documented, bounded numeric policy consistent with PostgreSQL's normalized JSONB text and Jackson read constraints. Validate both inputs and executor outputs before persistence. Do not simply allow unbounded expanded numbers. Add actual PostgreSQL round-trip tests at the exact normalized-token limit and one over, including positive/negative/fractional/scaled-zero forms and snapshot/result reload after context reconstruction.

The original JSONB NUL/surrogate/range/descriptor-metadata finding was corrected before this reviewed commit and is not an unresolved defect here. Other early source-review corrections were also present. No additional blocking defect was confirmed during this pass.

## Independent verification completed

On the reviewed source, with Java 21 and Docker PostgreSQL/RabbitMQ:

```text
./gradlew.bat test :extension-sdk:build :extension-example:build bootJar :worker:bootJar --rerun-tasks --console=plain
```

**BUILD SUCCESSFUL in 3m15s; all 29 tasks executed.** Fresh XML reports were independently inspected:

| Module | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| Backend | 581 | 0 | 0 | 5 |
| Worker | 18 | 0 | 0 | 0 |
| Extension SDK | 15 | 0 | 0 | 0 |
| External example | 1 | 0 | 0 | 0 |

The five disabled cases are the pre-existing `WorkerIntegrationTest` scenarios; they are not counted as passed. All new runtime tests actually executed, including real PostgreSQL/RabbitMQ and installed-provider execution.

Also independently passed:

- Modeler `npm run lint`, `npm run build`, `npm run build:desktop`.
- `node tests/extensions-runtime-preservation-ui.mjs` in Chrome: actual Modeler offline runtime-config preservation, read-only guidance, label edits, unknown/null config and legacy assignment behavior.
- `extension-example/test-classpath-install.ps1 -JavaHome <Java21>`: both actual executable backend and worker discovered the external example JAR through PropertiesLauncher. The smoke kept execution disabled; real execution is covered separately by broker integration tests. Its owned application processes/database container were cleaned up.

The numeric reproduction used a separate task-owned temporary database, removed afterward. Probe files remain only under ignored `.gradle`; QA changed no production or test source.

## Scope reviewed and remaining limits

Reviewed the complete 55-file change: SDK/discovery/example packaging; schema-1 compatibility; server-owned exact deployment bindings; durable UUID/attempt/fence claims and result application; manual retry and safe incident/boundary handling; secret-reference ownership/canary protections; runtime-off defaults; V49 upgrade/deletion linkage; and narrow Modeler preservation changes.

Existing compiler/Gradle deprecation and large frontend-bundle warnings remain nonblocking. The generic Hibernate-backed variable-query precision limitation is disclosed separately; it does not excuse unreadable new invocation snapshots/results in BUG-2. Functional durable-state recovery tests do not certify orchestration power-loss/HA, capacity, cross-host clock skew or exactly-once external effects. Interactive Electron/installer packaging was not run. The real broker runtime fixture disables local security; existing filter-chain regressions and source guard review supply separate authorization evidence, not an exhaustive new phase-3 authorization matrix.

## Handoff and retest

Next role: `easybpm_developer`, fix **BUG-2** without unrelated changes, preserve its identifier, and return the revised source and evidence for a **fresh independent QA pass**. Retest must include the actual JSONB numeric normalization cases, safe failure/no partial writes, restart-like snapshot/result reads, the affected full backend/worker checks, and no regression to SDK/example/legacy HTTP behavior. Passing existing tests alone does not close this defect.

CHANGES_REQUESTED
