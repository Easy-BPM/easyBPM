# EasyBPM TypeScript Client SDK

Experimental `@easy-bpm/client` 0.1.0, aligned with the EasyBPM API in story #97. This HTTP client integrates external applications. The separate JVM `extension-sdk` installs trusted Actions into self-managed backend/worker processes; this package does not install or execute extensions and adds no Modeler controls.

Node.js **22+**, ESM, or a modern browser supporting fetch, URL and AbortController. No runtime dependencies. TypeScript declarations are included. CommonJS require is not supported. Use HTTPS outside a trusted local test environment.

## Build and install locally

```sh
cd client-sdk
npm ci
npm test
npm run check:examples
npm run check:package
npm pack
# In your application's directory:
npm install /absolute/path/to/client-sdk/easy-bpm-client-0.1.0.tgz
```

Nothing is published to a registry. For a future release, review API compatibility, update the package version and lock, run the checks and integration below, inspect `npm pack --dry-run`, and distribute the reviewed tarball. Registry publication requires separate authorization. Version 0.x is experimental; pin the client and server versions together and rerun integration tests on upgrades.

## Configure and use

```ts
import {EasyBpmClient,EasyBpmError} from '@easy-bpm/client';

const client = new EasyBpmClient({
  baseUrl: 'https://bpm.example.com/easybpm',
  bearer: () => credentialStore.currentCredential(),
  timeoutMs: 30_000,
});
const started = await client.startProcess('expense-approval', {
  amount: 1250.75, approved: false, details: {items: [1, null, 'travel']},
});
const current = await client.getProcess(started.id);
```

`credentialStore` is application-owned; replace it with your secret-store integration. The bearer provider is evaluated exactly once per call, so the application can rotate credentials. Credentials are never embedded in this package. There is no login, refresh, administration client, logging, telemetry or automatic retry.

Supported methods: `startProcess`, `getProcess`, `listProcesses`, `getProcessVariables`, `listTasks`, `getTask`, `searchTasks`, `claimTask`, `unclaimTask`, `saveTaskDraft`, `completeTask`, and `publishMessage`. See compiled [journey examples](examples/journey.ts). Task completion returns a **string**; variable queries return an **array of ProcessVariable records**. Pagination is explicit and zero-based, e.g. `listTasks({page:0,size:20,sort:['createdAt,desc','id,asc']})`. No pages are automatically fetched.

Every method accepts a final `{signal, timeoutMs}` option. The default timeout is 30 seconds; overrides must be positive safe integer milliseconds up to 2,147,483,647. The deadline covers credential resolution, fetch and response consumption. Cancellation before dispatch sends no request. For a custom `fetch`, supply the native fetch signature and honor signal, `redirect:error`, `credentials:omit` and `cache:no-store`. The SDK settles even if a provider/transport ignores abort; it cannot force application-owned code to stop. Synchronous blocking code cannot be interrupted by a JavaScript timer.

Base URLs may include a reverse-proxy path. HTTP(S) is required; embedded credentials, query strings and fragments are rejected. Redirects fail rather than forwarding a credential to a different target. Browser deployments need server-configured CORS and a suitable user-session credential. **Keep machine credentials in a backend service**, never in browser bundles or local storage. Browser cookies are not sent by this client.

## Permissions

Scoped service credentials are provisioned by an administrator through EasyBPM API Clients (#57). Process methods require `processes:read`/`processes:write`; task reads/search require `tasks:read`; task mutations require `tasks:write`; messages require `messages:publish`. A scope does not override task visibility, assignment, candidate-user or candidate-group rules. API-client principals have no groups. A task operation may still return 403. Existing process read permissions do not imply new tenant isolation.

JSON values preserve explicit null, booleans, nested objects and arrays. Undefined, sparse arrays, bigint, nonfinite numbers, negative zero, cycles, accessors, hidden properties and non-plain objects are rejected before transport. Numbers use JavaScript precision; use strings for business identifiers/decimals requiring exact precision. Existing backend variable-query rendering can also limit decimal precision. Timestamps remain strings.

## Errors and uncertain outcomes

Catch `EasyBpmError`. `kind` distinguishes configuration, authentication (401), forbidden (403), not_found, conflict, validation, limit, server, http, network, timeout, cancelled and protocol; `status` retains the HTTP status when available. Diagnostics contain SDK-owned text only. Raw response bodies, provider/transport causes, URLs, credentials and payloads are discarded. Existing API errors are heterogeneous; this client does not invent a uniform server envelope. Successful payloads remain business data and may contain sensitive variables: the caller owns their handling.

`outcome` is `not_dispatched`, `read_only` or `unknown`. Mutations may commit before a timeout, cancellation, network failure, malformed success or HTTP error. No mutation or read is retried automatically. Reconcile known instance/task IDs through GET before any deliberate repeat. A start response of 422 can already have created a failed instance; current APIs offer no start idempotency key or business-key lookup, so operator/business-record reconciliation may be required. A completion 409 may mean `TASK_COMPLETED_WITH_INCIDENT`: the task is already completed and an administrator must handle the incident. The client preserves 409 as conflict and discards its body; **do not retry completion blindly**.

For messages, provide a stable `messageId` in the JSON body. After an uncertain result, the application may deliberately resend the **same event** with the same ID under the backend's existing deduplication contract. Reusing an ID with a changed payload still returns the original result. HTTP-200 statuses `success`, `unmatched`, `failed` and `received` are returned as typed acceptance data; acceptance is not a promise of successful correlation. The client does not require the Idempotency-Key header, which is absent from the current default browser CORS allowlist.

## Actual-backend integration

From the repository root, with Java 21, Docker and Node 22+ available, first build this package and then run:

```powershell
$env:EASYBPM_SDK_INTEGRATION='true'
./gradlew.bat :test --tests '*ClientSdkIntegrationTest' --console=plain
```

On POSIX use `EASYBPM_SDK_INTEGRATION=true ./gradlew :test --tests '*ClientSdkIntegrationTest'`. This opt-in fixture starts the real backend on a random port with security enabled and a test PostgreSQL container, provisions short-lived test API clients and a BPMN definition, then runs `examples/integration.mjs` through the built public entry point. Credentials reach the child through stdin, not command arguments. It verifies start/query/variables, task search and eligibility, 401/403, draft/claim/unclaim/completion, message correlation/dedup/unmatched and process completion. RabbitPublisher is mocked: this synchronous journey does not certify asynchronous workers. Ordinary backend test runs skip this Node-dependent fixture.

```mermaid
sequenceDiagram
    participant App as External backend
    participant SDK as TypeScript client
    participant Vault as Credential provider
    participant API as EasyBPM API
    App->>SDK: Process, task or message operation
    SDK->>Vault: Obtain current bearer
    Vault-->>SDK: Application-owned credential
    SDK->>API: One bounded HTTP request
    API->>API: Authenticate, authorize and commit
    API-->>SDK: Existing JSON or text response
    SDK-->>App: Typed result or safe error
    Note over App,API: Unknown outcomes require reconciliation
```
