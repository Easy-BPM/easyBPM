# EasyBPM Extension SDK (experimental)

The standalone SDK supports descriptor authoring and the experimental trusted JVM runtime from [#96](https://github.com/Easy-BPM/easyBPM/issues/96). Schema 1 HTTP descriptors remain compatible with the Modeler's HTTP Action adapter. Schema 2 JVM packages provide executors through Java ServiceLoader, executed only by the opt-in worker runtime. Generic custom Action UI and the separate Client SDK are outside this SDK release.

Build locally with Java 21:

```text
./gradlew.bat :extension-sdk:build
```

The resulting `extension-sdk/build/libs/extension-sdk-0.1.0-experimental.jar` contains no Spring/backend dependencies. Consume it as a Gradle project dependency in this checkout, or use the local JAR with Kotlin standard library on the consumer classpath. No Maven package has been published.

```kotlin
import com.easy.bpm.extensions.sdk.*

val extension = ExtensionDescriptor(
    id = "org.example.crm", version = "1.0.0", name = "CRM",
    actions = listOf(ActionDescriptor(
        id = "lookup", name = "Lookup customer",
        configuration = listOf(FieldDescriptor("connection", "Connection", "secret-reference")),
        inputs = listOf(FieldDescriptor("customer-id", "Customer ID", "string", true)),
        outputs = listOf(FieldDescriptor("customer", "Customer", "json"))
    ))
)
check(ExtensionValidator.validate(extension).isEmpty())
```

Java consumers can use the generated constructors, getters and static `ExtensionValidator.validate(descriptor)` method. Collections default to empty in Kotlin/overloaded Java constructors; actions must contain at least one element. Types and kind are strings to allow safe diagnostics for unsupported values. Supported types: `string`, `number`, `boolean`, `json`, and configuration-only `secret-reference`. Schema 1 accepts only `http`; schema 2 accepts only `jvm`. Descriptors carry no field values/defaults, tokens, scripts, icons or URLs; an `endpoint` field declares a name/type, never an actual target URL. Plain metadata is data and must be escaped when rendered.

## Approval and installation

An operator reviews a descriptor and includes an `ExtensionDescriptorProvider` bean in the **backend application distribution**. The provider interface belongs to the backend integration layer, not the standalone SDK. For example, a backend configuration can register:

```kotlin
@Bean fun approvedCrmDescriptor() = ExtensionDescriptorProvider { listOf(extension) }
```

The bean route remains available for descriptor-only metadata. Executable packages instead implement the SDK's `ExtensionPackageProvider` and register `META-INF/services/com.easy.bpm.extensions.sdk.ExtensionPackageProvider` in an approved JAR; see [the independently packaged example](../extension-example/README.md). No per-package backend/worker source edit is required. Rebuild/restart every backend and worker replica with the same approved packages. Providers are trusted deployment code; validation is not a code sandbox. There is no install/upload/mutation API, hot reload, automatic latest resolution or per-tenant catalog. Descriptor-only registration requires no migration; the opt-in runtime uses its own appended invocation migration. The fixed catalog and SDK package snapshots freeze lists/maps; duplicate id/version, invalid descriptor, unsupported runtime API or missing/extra executor registration prevents startup.

## Contract and limits

Schema versions are `1` (HTTP metadata) and `2` (JVM execution); both retain the same JSON shape. Extension IDs are <=128 lowercase ASCII dotted/hyphenated characters and must contain a separator. Action/field IDs are <=64 lowercase ASCII characters with optional hyphen/underscore separators. Versions are exact release `major.minor.patch`, each component <=2147483647, without leading zeros, prerelease, build suffixes or ranges. Names/labels are nonblank <=120 characters, descriptions/help <=2000. At most 100 actions and 100 fields per configuration/input/output group. Validation returns deterministic `path`, `code`, `message` entries (maximum 100), inspects at most the first 100 entries of each group and never echoes rejected values. A collection-limit diagnostic makes any omitted tail invalid regardless of its contents. Unknown schema, kind/type and misplaced secret references fail explicitly. There is no JSON parser in the SDK; construct typed descriptors rather than deserializing untrusted unknown fields into them.

Catalog maximum: 100 extension versions, each <=1 MiB of backend-serialized UTF-8 JSON. HTTP JSON includes nullable `description`/`help` fields as null under the default mapper. Keys: `schemaVersion,id,version,name,description,actions`; actions contain `id,name,description,kind,configuration,inputs,outputs`; fields contain `id,label,type,required,help`.

## Discovery

- `GET /extensions` returns `{ "extensions": [{ "id": "net.easybpm.http", "version": "1.0.0", "name": "HTTP", "description": null, "actionCount": 1 }] }`, sorted by ID ascending and numeric version descending.
- `GET /extensions/net.easybpm.http/versions/1.0.0` returns the exact descriptor, preserving action order. Missing versions return 404 `EXTENSION_NOT_FOUND`; malformed references return 400 `INVALID_EXTENSION_REFERENCE`. Error messages do not echo supplied references.
- Existing Modeler/Admin authorities may read; anonymous receives 401, Portal-only/native scoped API clients receive 403. Existing globally-disabled security development mode is unchanged.

Bundled `net.easybpm.http@1.0.0` action `request` describes endpoint, method, authentication reference and JSON body. Existing API tasks support GET/POST/PUT/DELETE; phase-2 Modeler HTTP Actions materialize these existing settings with provenance. Schema-2 packages do not become generic Modeler adapters automatically. The Client SDK is a separate story consuming existing native API-client credentials.

## Trusted JVM execution contracts

```kotlin
class MyProvider : ExtensionPackageProvider {
    override fun packages() = listOf(ExtensionPackage(
        runtimeApiVersion = 1,
        descriptor = mySchema2Descriptor,
        executors = mapOf("my-action" to ActionExecutor { context, configuration, inputs ->
            // Pass context.invocationId to external systems as an idempotency key.
            // Read only a declared secret-reference field using context.secret("credential").
            mapOf("result" to inputs["value"])
        })
    ))
}
```

`ActionExecutionContext` exposes only `invocationId`, positive `attempt`, `deadline: Instant` and `secret(configurationFieldId)`. Java uses `getInvocationId()`, `getAttempt()`, `getDeadline()` and `secret(...)`; `ActionExecutor` is a Java-compatible functional interface. It never exposes a process mutator, database, broker or arbitrary credential resolver.

`ExtensionPackages.discover(classLoader)` uses ServiceLoader and validates runtime API 1, schema/kind compatibility, exact executor-key coverage, nonnull executor instances and duplicate package identities. Schema 1 packages require an empty executor map. Up to 100 providers/packages are inspected; discovery exceptions become fixed safe codes without attaching provider exceptions. Returned lists, descriptors and executor maps are immutable snapshots; the trusted executor objects themselves remain developer code.

`JsonValues.validate(value)` accepts null, strings, booleans, finite JVM primitive numbers, `BigDecimal`, `BigInteger`, string-keyed maps and ordered lists (JSON arrays). It never coerces/copies numbers. Binary/JVM arrays, sets, arbitrary JVM objects, non-string keys, cycles and NaN/infinity fail safely. Shared acyclic subobjects are valid. Maximum depth is 16 with the root at depth 0; an optional lower maximum is allowed. The SDK checks structure/depth, while backend/worker enforce serialized UTF-8 byte and declared-field/type limits. Returned executor data must pass both.

Treat exact released versions as immutable; install identical artifacts and verify SHA-256 across all replicas. Descriptor fingerprints check descriptor compatibility, not binary identity. A deadline/interruption cannot forcibly stop trusted JVM code. Unknown outcomes and explicit manual retries can repeat external effects; use the same invocation idempotency key across attempts. Never return/log secret values or arbitrary exception payloads. The platform denies undeclared/private/inactive secrets and rejects directly resolved secret canaries in results, but trusted hostile code can still log/encode/exfiltrate using its OS/JVM privileges. Production rollout also requires global payload-safety Epic #56 and representative operational validation.
