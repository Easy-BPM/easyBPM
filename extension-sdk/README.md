# EasyBPM Extension SDK (experimental)

Phase 1 of [#94](https://github.com/Easy-BPM/easyBPM/issues/94) is a **data-only JVM descriptor SDK and read-only backend catalog**. It does not execute actions, load plugins, add Modeler UI or provide the separate Client SDK.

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

Java consumers can use the generated constructors, getters and static `ExtensionValidator.validate(descriptor)` method. Collections default to empty in Kotlin/overloaded Java constructors; actions must contain at least one element. Types and kind are strings to allow safe diagnostics for unsupported values. Supported types: `string`, `number`, `boolean`, `json`, and configuration-only `secret-reference`. The only kind is `http`, which declares intent, not a new execution handler. Descriptors carry no field values/defaults, tokens, scripts, icons or URLs; an `endpoint` field declares a name/type, never an actual target URL. Plain metadata is data and must be escaped when rendered.

## Approval and installation

An operator reviews a descriptor and includes an `ExtensionDescriptorProvider` bean in the **backend application distribution**. The provider interface belongs to the backend integration layer, not the standalone SDK. For example, a backend configuration can register:

```kotlin
@Bean fun approvedCrmDescriptor() = ExtensionDescriptorProvider { listOf(extension) }
```

Rebuild/restart every backend replica with the same catalog. The provider is trusted deployment code; descriptor validation is not a code sandbox. There is no install/upload/mutation API, hot reload, automatic latest resolution or per-tenant catalog. No database migration is needed. The fixed catalog deep-copies and freezes lists at startup; duplicate id/version or invalid/capacity-exceeding registration prevents startup.

## Contract and limits

Schema version is `1`. Extension IDs are <=128 lowercase ASCII dotted/hyphenated characters and must contain a separator. Action/field IDs are <=64 lowercase ASCII characters with optional hyphen/underscore separators. Versions are exact release `major.minor.patch`, each component <=2147483647, without leading zeros, prerelease, build suffixes or ranges. Names/labels are nonblank <=120 characters, descriptions/help <=2000. At most 100 actions and 100 fields per configuration/input/output group. Validation returns deterministic `path`, `code`, `message` entries (maximum 100), inspects at most the first 100 entries of each group and never echoes rejected values. A collection-limit diagnostic makes any omitted tail invalid regardless of its contents. Unknown schema, kind/type and misplaced secret references fail explicitly. There is no JSON parser in the SDK; construct typed descriptors rather than deserializing untrusted unknown fields into them.

Catalog maximum: 100 extension versions, each <=1 MiB of backend-serialized UTF-8 JSON. HTTP JSON includes nullable `description`/`help` fields as null under the default mapper. Keys: `schemaVersion,id,version,name,description,actions`; actions contain `id,name,description,kind,configuration,inputs,outputs`; fields contain `id,label,type,required,help`.

## Discovery

- `GET /extensions` returns `{ "extensions": [{ "id": "net.easybpm.http", "version": "1.0.0", "name": "HTTP", "description": null, "actionCount": 1 }] }`, sorted by ID ascending and numeric version descending.
- `GET /extensions/net.easybpm.http/versions/1.0.0` returns the exact descriptor, preserving action order. Missing versions return 404 `EXTENSION_NOT_FOUND`; malformed references return 400 `INVALID_EXTENSION_REFERENCE`. Error messages do not echo supplied references.
- Existing Modeler/Admin authorities may read; anonymous receives 401, Portal-only/native scoped API clients receive 403. Existing globally-disabled security development mode is unchanged.

Bundled `net.easybpm.http@1.0.0` action `request` describes endpoint, method, authentication reference and JSON body. Existing API tasks support GET/POST/PUT/DELETE; this catalog does not change or execute them. Later Modeler actions may materialize existing API task settings with provenance. Custom executable extensions need a separate worker version/capability contract. The Client SDK is a separate story consuming existing native API-client credentials.
