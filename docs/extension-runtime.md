# Trusted JVM Action runtime (experimental)

Phase 3 of [#96](https://github.com/Easy-BPM/easyBPM/issues/96) adds developer-authored JVM Actions. The runtime is **disabled by default** in both backend and worker. Global payload protection (#56), representative capacity tests and operational rehearsal remain prerequisites for production rollout. No production-capacity guarantee follows from these functional tests.

## Architecture

```mermaid
flowchart LR
    Developer[Developer builds SDK provider JAR] --> Operator[Operator reviews and installs identical artifacts]
    Operator --> Backend[Backend descriptor catalog]
    Operator --> Worker[Worker exact-version executors]
    BPMN[ServiceTask config.extensionInvocation] --> Backend
    Backend --> Ledger[(PostgreSQL invocation and attempt ledger)]
    Ledger --> Dispatch[Recovery scanner]
    Dispatch --> Rabbit[RabbitMQ UUID and attempt notification]
    Rabbit --> Worker
    Worker --> Claim[Atomic claim with fence and deadline]
    Claim --> Action[Trusted Action execution]
    Action --> Ledger
    Ledger --> Apply[Backend validates and applies outputs once]
    Apply --> Process[Process advances or opens a safe incident]
```

The backend owns process state. RabbitMQ carries hints containing only protocol version, invocation UUID and attempt. Acknowledging a hint is not acknowledging Action completion: pending ledger rows are redispatched, and stored results are reapplied after interruption. Claims and result writes are fenced in PostgreSQL. No external code runs while holding a process transaction lock.

## Build and install

Build Java 21 artifacts with:

```text
./gradlew.bat test :extension-sdk:build :extension-example:build bootJar :worker:bootJar
```

See [the independent example](../extension-example/README.md) for the standalone SPI, ServiceLoader resource and external-classpath launch commands. Backend/worker production dependencies do not include that example. Install approved provider JARs in a controlled external directory on every backend and worker replica, check artifact SHA-256 values, and restart. Spring Boot's ordinary `java -jar` does not automatically load arbitrary external plugin directories; use the documented PropertiesLauncher/loader path.

The reproducible Windows packaging smoke test is `extension-example/test-classpath-install.ps1 -JavaHome <Java21>`. It starts an isolated PostgreSQL container, launches both actual executable JARs with the external example JAR, verifies catalog discovery over loopback, and cleans up its own processes/container. It disables execution and authentication only in those local test processes. Never use those test security settings in deployment.

Enable the runtime intentionally with `EASYBPM_EXTENSIONS_RUNTIME_ENABLED=true` (or `--easybpm.extensions.runtime.enabled=true`) in backend and worker. Optional settings: `easybpm.extensions.runtime.concurrency` (1–32; default 4), `admission-wait-seconds` (1–600; default 120), and the documented scanner delays. Normal PostgreSQL, RabbitMQ and vault-key settings must match the deployment. Backend applies Flyway V49 before workers run; do not modify existing migrations.

Schema 1 / HTTP Actions remain unchanged. Executable packages use descriptor schema 2, `kind=jvm`, runtime API version 1 and exact release versions. Invalid/duplicate providers fail safely; missing packages or descriptor fingerprint mismatches never select latest. Fingerprints cover descriptor content, not executable binary signatures: operator code review/checksum verification remains mandatory.

## Author a process

The [specification](extensions-phase-3-spec.md) defines `config.extensionInvocation` inside an ordinary BPMN service task. It contains exact extension/version/action identity, typed configuration, static or exact-variable input bindings, named output-to-variable mappings, and optional timeout (1–120 seconds; default 30). The example identity is `org.example.customer@1.0.0/transform`.

Deploy BPMN through the existing authorized process API. The backend validates installed metadata and stores a server-owned definition binding; BPMN cannot install code or supply a trusted descriptor binding. Inputs are captured at entry and remain pinned for retries. All output mappings are validated before writes. A loop entry receives a fresh UUID; a retry keeps its UUID and increments the fenced attempt.

Generic custom-Action visual authoring is not delivered here. The Modeler preserves imported runtime config and displays it read-only; labels and layout remain editable. HTTP Action configuration from phase 2 still works normally. The Modeler is not an executable package installer.

Configuration fields declared `secret-reference` accept active workspace `@secret:NAME` references only. The execution context resolves only declared fields; private user credentials and arbitrary `$ENV` access are not exposed by this SPI. Resolved values cannot be returned directly in platform-managed outputs. Installed code has ordinary JVM/OS privileges: this is trusted code, not a hostile-code sandbox, and encoding/exfiltration or logging performed by malicious code cannot be prevented by this contract.

Local JSON limits: individual value 256 KiB, invocation snapshot 1 MiB, output map 512 KiB, depth 16, up to 100 bindings/fields. Limits use serialized UTF-8 JSON and reject rather than truncate workflow data. JSONB-incompatible Unicode/numeric values are rejected before persistence. Numeric values additionally require **at most 1,000 characters in PostgreSQL's normalized plain-number representation**, including sign and decimal point. This preserves the existing bounded JSON-reader limit after PostgreSQL expands exponent notation: `1e999` is accepted, while `1e1000` is rejected before a snapshot/result can become unreadable. Negative values and fractions include their sign/decimal characters in the same limit; zero with negative scale normalizes to `0`. Incompatible input/configuration is `INVALID_CONFIGURATION` (422 during deployment); incompatible Action output is `INVALID_OUTPUT`. Byte budgets apply to both compact serialized JSON and its normalized numeric representation, so arrays of short exponent tokens cannot bypass the existing payload limits by expanding in JSONB. Aggregate expansion violations are PAYLOAD_LIMIT; the runtime does not allocate expanded numeric strings to measure them. Reader limits are not increased. High-precision runtime input binding reads and ledger/output persistence are tested against PostgreSQL text; the pre-existing generic Hibernate-backed variable-query API may still render some decimals with reduced precision and is not globally redesigned by this story.

## Recovery and operations

- PENDING: accepted durable work awaiting a worker; scanner notifications are repeatable. Admission expiry becomes DISPATCH_TIMEOUT.
- RUNNING: one current fenced claim. Deadline or worker loss produces OUTCOME_UNKNOWN; expired work is not automatically executed again.
- SUCCEEDED: validated stored output waiting for backend application, then consumed transactionally with process advancement.
- FAILED / OUTCOME_UNKNOWN: safe fixed-code failure, applied to an error boundary or a WORKER incident linked by `extension_invocation:<UUID>`.
- CANCELLED: stop/move/delete or stale process state invalidated the invocation; late output cannot revive it.

Use existing administrator incident retry after diagnosing the result. Allowed retry reasons retain exact package/schema/config/input/output snapshots and idempotency key, incrementing attempt. Concurrent/stale retries return 409. Invalid configuration/output/payload require a new valid process entry rather than blind retry. Changes to process variables do not rewrite a previous attempt's captured inputs.

Pass `context.invocationId` to external systems as an idempotency key. Interruption is best effort; installed code may ignore it or finish an external side effect after timeout. Retrying an unknown outcome can repeat that effect. There is no exactly-once external guarantee. The executor has bounded concurrency and no unbounded local admission queue.

Keep immutable package versions needed by pending/retryable invocations installed. To upgrade, coexist exact versions rather than replacing binaries in place. To remove, drain/retire affected work first. Restore the exact approved package before retrying PACKAGE_UNAVAILABLE/PACKAGE_MISMATCH. To roll back, stop new admission, preserve ledger/definition bindings and restore compatible runtime artifacts; do not delete the ledger or assume older binaries understand schema 2.

Platform diagnostics retain fixed reason codes and bounded identity/attempt/count metadata, not arbitrary provider exception text, inputs, outputs or secret values. Metrics have bounded outcome/reason labels. Existing incident screens/retry permissions remain authoritative; no new dashboard UI is claimed.

See [implementation evidence](extensions-phase-3-implementation-evidence.md) for results and remaining independent-QA status.
