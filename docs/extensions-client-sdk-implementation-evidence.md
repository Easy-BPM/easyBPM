# TypeScript Client SDK implementation evidence — #97

Source story: [#97](https://github.com/Easy-BPM/easyBPM/issues/97), epic #93. Specification: [client SDK contracts](extensions-client-sdk-spec.md). Branch `codex/97-typescript-client-sdk`, stacked on PR #100 at `d69720ee6`.

## Scope

Standalone experimental ESM package `@easy-bpm/client` 0.1.0 under `client-sdk`, Node 22+ and modern browsers, native/injected fetch, no runtime dependencies. Existing process/task/message APIs only. No production Kotlin/controller, worker, database, Modeler, authentication or permission behavior changes. The only Kotlin addition is an opt-in real-HTTP integration test.

The package includes recursive JSON types, current response DTOs, explicit pagination, credential provider per call, one-request/no-retry transport, context-path URLs, cancellation and whole-call deadlines, SDK-owned diagnostics and conservative uncertain-mutation outcomes. Error bodies are discarded. The README covers permissions, machine credential placement, examples, local packing/install, message deduplication, completion incidents and start reconciliation limitations. Diagrams are in the spec and README.

## Acceptance evidence

| AC | Evidence |
| --- | --- |
| AC-1 | Start/get/list/variables transport contracts, compiled external journey, actual-backend fixture. |
| AC-2 | Task and message DTOs, request envelopes, search/paging/claim/draft/complete/correlation examples, eligibility/401/403 fixture. |
| AC-3 | Rotating provider calls, no package credentials/logging, safe 401/403 and malicious error canaries. |
| AC-4 | Heterogeneous HTTP status matrix, malformed-success/protocol tests, strict JSON and finite-response numbers. |
| AC-5 | No retries; provider/fetch/body deadline tests, pre/post-dispatch cancellation, late-provider no-dispatch test and reconciliation guide. |
| AC-6 | URL/path validation, actual HTTP redirect refusal, injectable fetch and browser-safe DOM declarations, environment/CORS guide. |
| AC-7 | Node tests, package/declaration build, examples, installed tarball consumer, real-backend fixture and independent APPROVED_FOR_HUMAN_REVIEW verdict. |

## Checks completed during implementation

- `npm test`: 22 tests passed, zero failures/skips. Includes actual local HTTP redirect and stalled-body servers.
- `npm run check:examples`: typed examples compile through the public package entry point.
- `npm run check:package`: actual locally packed tarball installed into a separate ignored consumer directory; ESM import and TypeScript compilation pass (`PACKED_CONSUMER_PASS`).
- `npm pack --dry-run`: package excludes source tests, dependency directories and integration provisioning.

The first backend integration attempt could not start because Docker was offline; Docker was then started. Subsequent actual integration exposed the real Spring `VIA_DTO` pagination shape and the current TaskSearchFilterDto requirement for an explicit default `EQUALS` operator; SDK contracts were corrected without changing the backend.

Independent source review identified BUG-SDK-1 (externally thrown EasyBpmError could carry secrets) and BUG-SDK-2 (nonfinite nested response JSON could escape). Both were corrected with request-local trusted diagnostics and finite JSON validation before returning responses, with dedicated passing regressions. Response object prototypes remain ordinary JSON objects.

Actual-backend integration passed: `EASYBPM_SDK_INTEGRATION=true ./gradlew.bat :test --tests '*ClientSdkIntegrationTest' --console=plain`, BUILD SUCCESSFUL in 51s, one test executed with zero failures/errors/skips. The built public SDK made real authenticated HTTP calls for process start/get/list/variables, task search/get/claim/unclaim/draft/complete, assigned-task visibility denial, scope denial, invalid-token 401, message correlation/duplicate/unmatched and final process completion. PostgreSQL was real; RabbitPublisher alone was mocked.

Pre-existing server limitation observed while preparing the fixture: the initial ProcessUserTaskHandler creates an available task without applying node-config assignee; the later TaskService path differs. The reference journey explicitly claims the available task before checking other-principal denial. This story does not correct or certify initial BPMN assignment configuration. Server assignment behavior deserves a separate follow-up.

BUG-SDK-3 from independent review (empty query/fragment URL delimiters) was also corrected; constructor regressions reject trailing `?` and `#`.

## Independent final review

[Independent QA](extensions-client-sdk-qa.md) approved exact source `8df148c25032f0f0ea5c92d89969be82b455f31a`: **APPROVED_FOR_HUMAN_REVIEW**, with all three SDK defects resolved. Fresh complete affected Java checks with SDK integration enabled passed in 4m46s: backend 590 tests (zero failures/errors, five pre-existing skips), worker 18, JVM SDK 15 and external example 1. The actual SDK integration executed, rather than being skipped. QA also independently passed the 22 Node tests, examples, installed tarball consumer and actual Chrome native-fetch ESM journey. GitHub SDK CI passed on the same source; Qodana annotations were outside this issue's diff.

This approval covers #97 only; PR #100 retains its separate review gate. No registry publication, deployment or merge performed.
