# Independent QA — Modeler Actions

Source: issue [#95](https://github.com/Easy-BPM/easyBPM/issues/95), epic #93, pull request [#99](https://github.com/Easy-BPM/easyBPM/pull/99). Reviewed 2026-11-30 against [approved specification](extensions-phase-2-spec.md), including coordinator-approved HTTP compatibility corrections, and the complete change from `e1ecdfc06` to **`bd5ff4c7cddb71cc627ff1a8e1849c0d70c683b1`**.

## Findings

No unresolved blocking defect was found in the reviewed change. This is a fresh phase-2 review; the earlier phase-1 approval was not reused. QA did not edit production or test source, create commits, or update the PR.

Early review corrections were re-inspected in their final form: own-property checks for descriptor fields, escaped descriptor help, explicit JSON transport encoding, workspace-only credential resolution, safe Action failure diagnostics, detached primitive-body restoration, and non-persistence of invalid credential text. Imported missing/changed encoding is preserved and blocks Action deployment; it is not silently repaired by export. Recompile is explicit and detach retains the materialized transport marker.

## Acceptance evidence

| Criterion | Independent review and execution |
|---|---|
| AC-1 | Actual React/Chrome editor harness passed catalog search, explicit versions, unsupported capability handling, keyboard selection, nonmutating selection, apply/retain/reset/detach and cancellation. Source patches preserve node identity and graph data. |
| AC-2 | Eight domain/XML tests and Chrome checks passed typed static/variable bodies, falsy/null/nested values, precision and resolver-token guards, URL/method/auth validation, mapping compatibility, invalid-draft retention and atomic snapshot updates. Actual worker HTTP tests verified current runtime values and root JSON primitives. Invalid credential text remains local component state; only a safe blocking flag is persisted. |
| AC-3 | Compiler-generated BPMN fixture equality, actual-App import/export checks and domain restoration tests passed. Metadata, exact references, typed bodies/mappings, unknown properties and invalid/future drafts survive. Detached marked JSON null/false/zero/empty-string/string/array restoration and missing-marker conflict preservation passed. |
| AC-4 | Actual App and service-helper Chrome checks passed fresh exact verification on repeated deployment, 401/403/404/503 failures, safe messages, backend/session race rejection and ordinary-task deployment without catalog availability. Source review verified context-bound response rejection and absence of a verified-descriptor cache across deployment attempts. |
| AC-5 | Desktop build and actual App harness with the desktop save bridge passed offline invalid/future XML save/reopen behavior. Editor checks verified guided controls disable when the exact descriptor cannot be verified, without erasing existing values or silently upgrading/detaching. |
| AC-6 | Seven PostgreSQL-backed worker integration tests passed: actual backend resolver, actual WorkerListener/local HTTP calls and actual callback/output mapping; current runtime bindings; missing-variable safe failure; root JSON primitives; unmarked legacy bodies; workspace/environment/Basic reference authentication; private-secret denial; and sanitized HTTP failure persistence. Only RabbitTemplate transport is intercepted. Source review verified the same generic diagnostic is used in marked retry/final logs and DLQ reasons. |
| AC-7 | Required independent checks below passed. Documentation explains the supported adapter, exact-version policy, credentials, offline/detach behavior, architecture/journey and runtime limits. No migration, arbitrary-code execution, SDK descriptor-schema change, Admin or Portal modification was introduced. |

## Independently executed checks

With Java 21 and local Docker/PostgreSQL:

```text
./gradlew.bat test :extension-sdk:build --rerun-tasks --console=plain
```

**BUILD SUCCESSFUL in 3m39s; all 18 tasks executed.** Fresh XML reports were inspected:

| Module | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| Backend | 571 | 0 | 0 | 5 |
| Worker | 7 | 0 | 0 | 0 |
| Extension SDK | 6 | 0 | 0 | 0 |

The five pre-existing disabled cases are in `com.easy.bpm.integration.worker.WorkerIntegrationTest`: retry count, completed-request retrieval, idempotency key, querying multiple DLQ messages, and max-retry DLQ transition. They are not counted as passing tests. All seven new worker cases executed without skips.

From `easy-bpm-modeler`, independently executed and passed:

- `npm run lint`.
- `npm run test:extensions`: eight passed, no skips.
- `npm run test:extensions:ui`: editor and actual-App Chrome harnesses passed.
- `npm run build` and `npm run build:desktop`.

`git diff --check e1ecdfc06..HEAD` passed. All checks above tested the SHA identified at the top; no production or test edits followed during this review. Generated outputs remained outside the source diff.

## Limits and handoff

Chrome and Docker tests required permitted local access; they actually executed and were not marked passed while unavailable. Existing bundle-size and compiler/Gradle deprecation warnings remain nonblocking. Browser HTTP responses are mocked; real HTTP and persistence are covered separately by the worker integration suite. The desktop bridge is exercised by the browser harness; an interactive Electron session and installer packaging were not run. This review does not claim RabbitMQ availability/load, 500,000-instance capacity, arbitrary extension execution, or general payload hardening.

The five existing disabled worker scenarios remain a disclosed baseline limitation. Final retry/DLQ diagnostic sanitization was verified by source review; the new HTTP failure test exercises the first persisted failure rather than a complete broker-driven retry cycle.

Next role: human reviewer. Review the additive body-encoding transport contract, reference-only authentication and authoring/deployment separation together. No unresolved blocking defect remains for the bounded phase-2 scope.

APPROVED_FOR_HUMAN_REVIEW
