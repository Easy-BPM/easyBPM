# TypeScript Client SDK specification — story #97

Status: READY FOR IMPLEMENTATION. Source: [#97](https://github.com/Easy-BPM/easyBPM/issues/97), epic #93. This story is independent of JVM extension execution (#96). The SDK is an external application's HTTP client; it neither loads extension packages nor adds Modeler controls.

## Context and journey

A developer installs a local package, configures the EasyBPM service URL and an application-owned bearer provider, starts a deployed process, queries its state, interacts with an authorized task, and publishes a correlated message. The backend remains responsible for authorization, task eligibility, state transitions and message deduplication. The client replaces repeated transport code without widening access.

Confirmed sources: `ProcessController.kt`, `TaskController.kt`, `TaskResponseDto.kt`, `TaskSearchDtos.kt`, `ProcessInstance.kt`, `ProcessDefinition.kt`, `ProcessVariable.kt`, `SecurityConfig.kt`, `ApiClientAuthenticationFilter.kt`, `TaskService.kt`, and `MessageEventInboxService.kt` under `src/main/kotlin/com/easy/bpm`.

## Scope and decisions

- Standalone `client-sdk` package; ESM; Node.js 22 or newer and modern browsers with native fetch, URL and AbortController. No runtime dependency is required. Pin development dependencies and commit the package lock.
- Configurable HTTP(S) base URL including a reverse-proxy context path, native-fetch-compatible transport injection, async or synchronous bearer provider evaluated per request, finite positive timeout, per-call cancellation.
- Scope is the process, task and message operations in the table below. No deployment, administrative task reassignment, identity/credential provisioning, document/form clients, implicit polling, retries, registry publication, or backend/frontend behavior change.
- Machine credentials belong in a backend service. Browser use requires an appropriate user credential and server-approved CORS; the package does not bypass CORS or hold a machine secret for the user.
- Root-approved choices above resolve the issue's runtime/transport questions. There is no blocking product question.

## Functional requirements and API boundary

FR-1: Expose typed operations matching these existing endpoints; URL-encode each identifier as one path segment. Always send start/draft/complete variables inside `{variables: ...}`. Do not invent an assignee override for authenticated completion.

| Client capability | HTTP endpoint / request | Success response | Native API-client scope |
| --- | --- | --- | --- |
| Start deployed process by key | POST `/processes/{processId}/start`, `{variables?: JsonObject}` | 200 ProcessInstance | `processes:write` |
| Get instance | GET `/processes/instances/{id}` | 200 ProcessInstance | `processes:read` |
| List instances | GET `/processes/instances`, page/size/repeated sort | 200 Page<ProcessInstance> | `processes:read` |
| Get instance variables | GET `/processes/instances/{id}/variables` | 200 ProcessVariable[] (not a name/value map) | `processes:read` |
| List tasks | GET `/tasks`, pagination | 200 Page<Task> | `tasks:read` |
| Get task | GET `/tasks/{id}` | 200 Task | `tasks:read` |
| Search tasks | POST `/tasks/search`, `{filters: [...]}`, pagination in query | 200 Page<Task> | `tasks:read` |
| Claim / unclaim | POST `/tasks/{id}/claim` or `/unclaim`, no invented body | 200 Task | `tasks:write` |
| Save task draft | POST `/tasks/{id}/draft`, `{variables: JsonObject}` | 200 Task | `tasks:write` |
| Complete task | POST `/tasks/{id}/complete`, `{variables: JsonObject}` | 200 plain text `Task completed successfully` | `tasks:write` |
| Publish message | POST `/processes/messages`, `{messageId?,messageName,correlationKey,variables?}` | 200 MessageAcceptance | `messages:publish` |

FR-2: Pagination is explicit, zero-based `page`, positive `size`, repeated `sort=field,asc|desc`; do not auto-fetch all pages. Preserve the actual `WebConfig.kt` Spring `VIA_DTO` envelope: `{content: T[], page: {size, number, totalElements, totalPages}}`. This configuration was confirmed during real-backend integration; the controller's internal Page type is not the wire envelope. POST task search is a read operation despite its verb.

FR-3: Represent JSON recursively as null, boolean, finite number, string, arrays and objects. Reject values that JSON serialization silently loses or changes (undefined object properties, nonfinite numbers, bigint, cyclic objects, unsupported instances), before transport. Document JavaScript number precision and backend decimal rendering limitations; no arbitrary-precision promise. Preserve explicit null, nested values and array order. Validate nonempty identifiers, safe positive integer numeric IDs, pagination and timeout locally with safe typed configuration errors.

FR-4: Resolve the bearer provider once for each call, allowing consumer-managed rotation. Send `Authorization: Bearer <credential>` only to the configured target. Do not refresh or retry on 401. Reject credential-bearing base URLs, base query/hash components, invalid protocol, malformed credentials/header injection, and redirect-following that could change the target. Base-path joining must preserve the configured context path. No user-configurable arbitrary request URL.

FR-5: Publish sends caller-supplied `messageId` in the JSON body. No generated idempotency promise for other operations. The backend also accepts `Idempotency-Key` with precedence, but its current browser CORS allowlist excludes that header: do not require that header for this SDK. Reusing a messageId returns the original inbox result even if the later payload differs; callers must use a stable ID only for the same intended event. Message statuses `success`, `unmatched`, `failed`, `received` are successful HTTP acceptance results, not SDK transport exceptions. Preserve `messageId`, `messageName`, `correlationKey`, `correlated`, `duplicate`, and fixed backend message text.

## Data contracts

FR-6: Public DTOs match current JSON names, nullable fields and string timestamps; do not turn timestamps into Date instances or rename `currentNode` to plural.

- ProcessStatus: ACTIVE, WAITING, COMPLETED, FAILED, CANCELLED. ProcessInstance: id, processDefinition, status, currentNode (string[] or null), nodeHistory, errorMessage/errorNodeId nullable, createdAt/updatedAt, parentInstanceId/callActivityNodeId/completionNodeId nullable, nestingLevel. Definition: id, key, processName/description nullable, version, definitionJson and definitionXml (legacy name contains the persisted definition payload; do not reinterpret it).
- ProcessVariable: id, processInstanceId, name, value (JSON), createdAt, updatedAt.
- TaskStatus: PENDING, COMPLETED. Task: id, title nullable, name, description nullable, processInstanceId, nodeId, assignee nullable, candidateUsers/candidateGroups arrays, status, createdAt, completedAt nullable, formDbId/formId nullable, variables object; dueDate/slaStatus/slaTimeZone/completedWithinSla nullable or optional as the API supports. SlaStatus: ON_TRACK, AT_RISK, OVERDUE, COMPLETED (`SlaPolicy.kt`).
- Task filters: field, operator (EQUALS, NOT_EQUALS, IN, NOT_IN, GREATER_THAN, GREATER_THAN_OR_EQUAL, LESS_THAN, LESS_THAN_OR_EQUAL, CONTAINS, STARTS_WITH, ENDS_WITH), value nullable JSON, values optional JSON[], scope TASK or PROCESS, name optional. Filters are AND-combined; backend owns field/operator eligibility.

FR-7: Successful response handling must distinguish JSON from plain text. Invalid expected success payloads produce a safe protocol error rather than a fabricated DTO. Public type assertions do not establish server-side validation; document the supported API version and keep boundary fixtures traceable to controller/DTO sources.

## Permissions and visibility

Native API credentials are the caller-provided #57 bearer, not a client-id/secret login endpoint. They have principal username `api-client:<uuid>`, no groups, and scope authorities. Scope grants endpoint access, not universal task eligibility. Lists/searches remain server-filtered. Assigned tasks are visible to the assignee; unassigned tasks require the candidate-user and candidate-group conditions implemented by TaskService. A machine client with tasks:write can still receive 403. Claim/unclaim/draft require an authenticated principal. For a user token, the existing portal/admin/modeler permission routes apply; the SDK performs no local permission grants. Current process read endpoints are permission-scoped and do not introduce tenant filtering in this story. Never describe scope alone as tenant isolation.

## Error and outcome behavior

FR-8: Provide safe typed distinctions for configuration/validation before dispatch, authentication (401), forbidden (403), not-found (404), conflict (409), validation (400/422), limit (413/429), server (5xx), other HTTP, network, timeout, cancellation and protocol errors. Preserve HTTP status separately from classification. Existing errors are heterogeneous: empty bodies, text, `{message}`, `{status,error}`, and controller-specific JSON. Do not require a uniform error envelope or infer future #56 error codes.

FR-9: Error strings/serialized fields contain only SDK-owned text and bounded safe metadata. Never expose the token, bearer-provider exception, raw response body/message, payload, arbitrary URL, transport cause/stack carrying secrets, or unvalidated correlation headers. A bounded allowlisted code may identify the existing `TASK_COMPLETED_WITH_INCIDENT` response: 409 means task is already COMPLETED and needs administrator attention; it is not an instruction to repeat completion. Start 422 may already include a failed created instance. Do not expose arbitrary error fields to obtain its ID.

FR-10: No operation retries automatically, including reads or token failures. Start/claim/unclaim/draft/complete/message timeout, cancellation after dispatch, network failure and malformed success may have committed. Surface/document unknown outcome rather than claiming rollback or safe retry. Caller reconciliation: known instance/task IDs via GET and variables; start outcome may require operator/business correlation because this API has no start idempotency key or business-key lookup; message callers may deliberately resubmit the same stable messageId under existing dedup semantics. Cancellation before dispatch must send no request. Timeout covers credential resolution and response consumption as well as fetch; late provider/fetch/body completion must not escape the deadline or leak resources.

## Non-functional, compatibility and observability requirements

NFR-1: No database, migration, worker, Modeler or production controller changes. Preserve BPMN XML and existing APIs. A new missing API capability belongs in follow-up backlog.

NFR-2: SDK must build declarations and importable ESM and produce a locally installable tarball. Document local install, version compatibility and release commands; do not publish to npm. Examples compile against the built package, not private source modules. Avoid dependency directories/generated build output in Git.

NFR-3: No automatic logging or telemetry. Consumer can classify safe errors without logging credentials or sensitive variables. Transport injection must preserve timeout/cancellation/redirection guarantees or have its obligations clearly documented and tested. Browser CORS remains deployment-owned; current default server policy allows localhost origins, not arbitrary production origins.

NFR-4: Baseline tests use supported Node with a controllable fetch and real HTTP responses; an integrated example must also run against the actual backend, not just mocks. Use owned isolated local infrastructure and security-enabled test identities/credentials where feasible. Fixture provisioning may use test-only infrastructure/controller helpers outside the public SDK. No production secrets or destructive actions against shared environments.

## Acceptance criteria and test matrix

| AC | Given / When / Then | Evidence required |
| --- | --- | --- |
| AC-1 | Given a deployed reference process and permitted credential, when the example starts then queries it, then typed IDs/state/variables match actual API responses. | Build/import test; start/get/list/variables contract fixtures; real-backend example execution. |
| AC-2 | Given eligible and ineligible tasks and a message wait, when task journeys/search and message correlation execute, then JSON types survive and server visibility/403 apply; message duplicate/unmatched/failed results remain distinguishable. | DTO request/response contracts, paging/filter encoding, actual authorized task/message journey and denial evidence. |
| AC-3 | Given rotating credentials and 401/403 or malicious echoed error text, when requests execute/fail, then provider is evaluated per call, statuses differ and token/payload/cause never leak. | Canary assertions on error message/stack/enumerable serialization; provider rejection; no replay after 401; browser guidance. |
| AC-4 | Given empty/text/JSON/malformed bodies and 400/404/409/413/422/429/500 responses, when consumed, then safe typed errors preserve status without assuming a shared envelope. | Transport matrix including 409 TASK_COMPLETED_WITH_INCIDENT, malformed success, and invalid local JSON. |
| AC-5 | Given a hanging provider/fetch/body, cancellation, network failure or late response, when deadline/cancel wins, then the operation settles once, no automatic repeated mutation occurs, and unknown-outcome reconciliation is documented. | Fake/real HTTP deadline and race tests; request-count assertions; no request for pre-cancel; documentation examples. |
| AC-6 | Given Node or browser transport and a context-path URL, when configured, then endpoint joining/encoding works without credential redirects or unsafe URL components; supported environments are explicit. | URL/path-injection/redirect tests, fetch injection, Node ESM consumer build, browser build/type compatibility and CORS limits. |
| AC-7 | Given the package and reference examples, when documented checks/local pack/install run and independent QA reviews the exact diff, then all required checks pass and diagrams explain application-SDK-API boundaries. | Tests, declarations/build, local packed consumer, actual backend integration evidence, diagrams, independent APPROVED_FOR_HUMAN_REVIEW. |

## Integration diagrams

```mermaid
sequenceDiagram
    participant App as External backend application
    participant SDK as TypeScript SDK
    participant Credentials as Application credential provider
    participant API as EasyBPM API
    participant DB as PostgreSQL
    App->>SDK: start process / task operation / publish message
    SDK->>Credentials: obtain current bearer
    Credentials-->>SDK: credential
    SDK->>API: one bounded HTTP request
    API->>API: authenticate, scope and visibility checks
    API->>DB: existing transactional operation
    DB-->>API: committed state
    API-->>SDK: existing JSON or text response
    SDK-->>App: typed result or safe typed error
    Note over App,API: Timeout can leave a committed operation; reconcile before deliberate retry
```

```mermaid
flowchart LR
    Developer[Extension developer] --> JVM[Extension SDK and installed JVM package]
    JVM --> Worker[Self-managed EasyBPM worker]
    Modeler[Modeler BPMN configuration] --> API[EasyBPM API]
    External[External application] --> Client[TypeScript Client SDK]
    Client --> API
    API --> State[PostgreSQL runtime state]
```

## Handoff

Next role: easybpm_developer. Implement the explicit scope and AC-1 through AC-7 without changing production API rules. Assumptions: an administrator provisions permitted processes/tasks/credentials; Node 22 is available; browsers receive user credentials only. Non-blocking risks: backend process responses expose legacy entity shapes; JavaScript numeric precision; existing error text can contain internal information (discard it); production CORS setup; no start reconciliation endpoint by business key; machine clients cannot impersonate user/group task candidates. Independent QA must test exact final source and own its verdict. No registry publication or merge is authorized by this specification.
