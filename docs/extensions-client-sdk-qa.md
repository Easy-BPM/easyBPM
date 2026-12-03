# Independent QA — TypeScript Client SDK (#97)

Reviewed source: `8df148c25032f0f0ea5c92d89969be82b455f31a`, branch `codex/97-typescript-client-sdk`, compared with base `d69720ee6b5c30615ecf31767513d983b27c9303`. Source issue: [#97](https://github.com/Easy-BPM/easyBPM/issues/97). Contract: [approved SDK specification](extensions-client-sdk-spec.md). Review date: 2026-12-02.

## Findings

No unresolved blocking defect remains in the #97 delta. Independent review identified the following defects during development; the developer corrected them and QA retested the final source. QA edited no production or test source.

| Identifier | Severity / AC | Original reproduction and expected behavior | Final evidence |
| --- | --- | --- | --- |
| BUG-SDK-1 | P2 / AC-3 | A bearer provider or injected transport threw an `EasyBpmError` with a secret-bearing `message` and `cause`. The original outer `instanceof` check rethrew the same untrusted object, exposing the canary. All callback exceptions must instead become fresh SDK-owned diagnostics. | Request-local trusted-error identities and wrapping at both callback boundaries prevent reuse. The original independent compiled-code probe now reports safe provider and transport results; dedicated canary regression passes. Pointer: `client-sdk/src/client.ts:101`. |
| BUG-SDK-2 | P2 / AC-2, AC-4 | HTTP-200 variable JSON containing `1e400` returned JavaScript Infinity; malformed enum objects could throw during coercion and be labeled network failures. Invalid expected success JSON must fail safely as protocol data. | Parsed JSON is recursively validated for finite values and supported structure before DTO validation; validation exceptions become protocol failures. Ordinary response-object prototypes are preserved. Independent overflow probe and dedicated regression pass. Pointer: `client-sdk/src/client.ts:142`. |
| BUG-SDK-3 | P2 / AC-6 | Base URLs ending in empty `?` or `#` passed truthiness checks. Appending an operation put it inside a query or fragment, leaving the actual HTTP path at the base path. Query and fragment components must be rejected even when empty. | Constructor checks serialized URL delimiters, while encoded path characters remain path data. Both empty-marker constructor regressions pass before any request. Pointer: `client-sdk/src/client.ts:61`. |

## Independent execution

On the reviewed source, using Node 22.16.0, Java 21 and local Docker PostgreSQL/RabbitMQ infrastructure:

- `npm test`: **22 passed**, zero failures/skips; includes real local HTTP redirect rejection and stalled-body deadline tests.
- `npm run check:examples`: public-entry-point TypeScript examples compile.
- `npm run check:package`: a real tarball is installed in a separate ignored consumer directory; ESM import and external TypeScript compilation pass (`PACKED_CONSUMER_PASS`).
- `npm pack --dry-run`: 13 package files, approximately 10.2 kB compressed; no dependency directory, source tests, integration credentials or provisioning fixture is packaged.
- Actual headless Chrome loads the built ESM entry point and performs start/get using native browser fetch against an owned local HTTP fixture. Context-path routing and Authorization are checked; exactly two API calls execute (`BROWSER_ESM_NATIVE_FETCH_PASS`). This verifies browser compatibility, not production CORS configuration or machine-secret storage.

The complete affected Java baseline was independently rerun with the SDK integration explicitly enabled:

```text
EASYBPM_SDK_INTEGRATION=true
./gradlew.bat :test :worker:test :extension-sdk:build :extension-example:build --rerun-tasks --console=plain
```

**BUILD SUCCESSFUL in 4m46s; all 25 tasks executed.** Fresh XML reports were inspected:

| Module | Tests | Failures | Errors | Skipped |
| --- | ---: | ---: | ---: | ---: |
| Backend | 590 | 0 | 0 | 5 |
| Worker | 18 | 0 | 0 | 0 |
| JVM Extension SDK | 15 | 0 | 0 | 0 |
| External JVM example | 1 | 0 | 0 | 0 |

The five skips are the existing disabled `WorkerIntegrationTest` cases, not passed tests. `ClientSdkIntegrationTest` independently executed **one test with zero failures/errors/skips**, including the real Node public SDK, random-port backend, PostgreSQL and security-enabled API credentials. The journey covers process start/get/list/variables; task search/get/claim/unclaim/draft/complete; assigned-task visibility denial and filtered lists; missing-scope 403 and invalid-token 401; message correlation, duplicate detection, unmatched acceptance and final process completion. Only RabbitPublisher is mocked in that synchronous fixture. The separate worker suite exercises its existing broker-backed paths.

## Acceptance traceability

| AC | Review and observable evidence |
| --- | --- |
| AC-1 | Actual authenticated start/query/variables journey, API-aligned entity DTOs, Spring VIA_DTO page shape and packed consumer compilation. |
| AC-2 | Existing task/message endpoints and envelopes, explicit search operator default, typed JSON round trips, task denial/filtering and message correlation/deduplication. Source review confirms message `failed`/`received` statuses remain returned acceptance data. |
| AC-3 | Per-call bearer resolution, distinguishable 401/403, no retry/refresh or logging, unsafe server bodies discarded, provider/transport error canaries rejected after BUG-SDK-1 correction. |
| AC-4 | HTTP-status matrix, protocol validation, strict local JSON checks and nonfinite-response regression. No fabricated uniform server error envelope. |
| AC-5 | No retry loop or implicit polling; provider/fetch/body deadlines, pre/post-dispatch cancellation, late-provider prevention and conservative mutation-outcome documentation. |
| AC-6 | Native/injected fetch, encoded segments and context paths, URL-component and redirect rejection, Node execution and actual Chrome ESM/native-fetch verification, explicit CORS/credential guidance. |
| AC-7 | Strict compilation, transport/contract tests, actual-backend fixture, external packed consumer, local release procedure, CI definition and integration diagrams. |

## Limits and scope

This approval covers the **#97 change only**. Running the base runtime tests does not replace a separate source-review verdict for PR #100/#96. No production Kotlin, database migration, worker, Modeler or permission behavior changed in this delta; unchanged frontend builds and production executable packaging were not repeated for #97.

The pre-existing initial `ProcessUserTaskHandler` assignment limitation is disclosed in the implementation evidence: the reference journey claims the available task before testing another principal's denial. The SDK does not fix or certify initial BPMN assignment configuration. Server task eligibility remains authoritative. Process scopes do not introduce new tenant isolation.

JavaScript numeric precision and existing backend decimal rendering remain documented limits. Runtime JSON validation uses a depth bound; untrusted arbitrarily large response bodies are not a platform payload-protection certification. Custom transports must honor the documented native-fetch options; deadlines settle the SDK but cannot force application-owned code or remote work to stop. Unknown mutation outcomes require reconciliation. Browser testing covers current Chrome and standard required APIs, not every browser/version or production CORS deployment.

Existing Java/compiler/Gradle deprecation warnings are nonblocking. No registry publication, production deployment, capacity guarantee or merge was performed. Next role: human reviewer, with the separate base-PR review gate preserved.

APPROVED_FOR_HUMAN_REVIEW
