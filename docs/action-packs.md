# Action Packs

Action Packs simplify installation of approved Java/Kotlin Actions in self-managed EasyBPM. A developer builds a versioned ZIP; an operator extracts it into an extensions directory shared by backend and worker. The applications use their normal `java -jar` entrypoints. Manual classpaths, PropertiesLauncher settings, SPI registration files and checksum editing are unnecessary for the starter journey.

This first delivery adds the starter, packaging tools and directory loading. The authenticated catalog verifies the local installation. Admin fleet-status screens and generic custom-Action authoring in the Modeler are follow-up work; the existing BPMN runtime contract remains in use.

## Create an Action

Build the tooling distribution from the matching EasyBPM release using Java 21:

```powershell
./gradlew.bat :action-pack-tools:installDist
./action-pack-tools/build/install/action-pack-tools/bin/action-pack-tools.bat init ../customer-action --id org.acme.customer --version 1.0.0
```

On Linux/macOS use `./gradlew` and the generated `bin/action-pack-tools` command. The distribution is also available as `:action-pack-tools:distZip` for transfer to another developer. Keep the complete distribution together; it includes the matching SDK, build tools and Gradle wrapper assets. No Maven publication is needed.

The generated project is independent of the EasyBPM repository. Edit `src/main/java/com/example/actionpack/Action.java`, then run this command **inside that project**:

```powershell
./gradlew.bat test actionPack
```

The first run may download Gradle; third-party dependencies use the project's configured repositories. The generated build creates provider registration, a contract smoke test, a manifest and checksums. For additional Actions or fields, edit `tooling/provider.java.template`; identity and version live in `gradle.properties`. Declare integration libraries as ordinary Gradle `implementation` dependencies. The matching SDK is compile-only and stays out of the pack.

Outputs under `build/action-packs` include:

```text
org.acme.customer-1.0.0.zip
org.acme.customer/
  1.0.0/
    action-pack.properties
    lib/
      easybpm-action-pack-1.0.0.jar
      additional-runtime-dependency.jar
```

The dependency file is illustrative; the sample needs no additional runtime library. The ZIP contains the `<id>/<version>/` tree. Only that tree belongs in the installation directory; do not copy the ZIP alongside installed packs or point the runtime at the mixed build-output directory.

To check a received, unpacked pack without initializing its provider:

```powershell
./action-pack-tools/build/install/action-pack-tools/bin/action-pack-tools.bat verify ./extensions/org.acme.customer/1.0.0
```

`verify` checks static structure, compatibility and content integrity. It does not execute the Action or establish that the publisher is trusted. The `pack` CLI command is also available for existing independent extension projects: supply a directory containing only the extension/runtime dependency JARs, `--id`, `--version`, and `--output`. It refuses to replace an existing release.

## Install on backend and worker

Review the extension code and approved artifact before installation. Use an operator-owned directory separate from user documents/uploads. For local Compose, extract the approved ZIP into a new or existing `extensions` directory at the repository root:

```powershell
New-Item -ItemType Directory -Force ./extensions | Out-Null
Expand-Archive ../customer-action/build/action-packs/org.acme.customer-1.0.0.zip -DestinationPath ./extensions
$env:EASYBPM_EXTENSIONS_RUNTIME_ENABLED='true'
docker compose -f docker-compose.yml -f docker-compose.action-packs.yml up -d --build backend worker
```

For an already running stack, explicitly restart backend and worker after changing the installed inventory; a changed host file does not trigger hot reload. Apply the same approved version to every replica before admitting its work. The overlay mounts the directory read-only at `/extensions` in both applications. `EASYBPM_ACTION_PACKS_DIR` optionally selects a different host directory. With the beta Compose file, set this to an absolute path because Compose resolves relative mounts against its first configuration file's directory.

The example explicitly enables the existing experimental Action runtime. Leave `EASYBPM_EXTENSIONS_RUNTIME_ENABLED` unset/false to load the catalog without enabling Action execution. Discovery can still initialize trusted provider code in both processes. Pack presence does not enable execution or change security, database, RabbitMQ, vault or concurrency settings. Existing production prerequisites from [the runtime guide](extension-runtime.md) still apply.

For standalone application JARs, set `EASYBPM_EXTENSIONS_DIRECTORY` to the same approved installation root and use the normal launch commands:

```text
java -jar <backend-release.jar>
java -jar <worker-release.jar>
```

The local default is `./extensions`; official Docker images use `/extensions`. An absent optional local default or an empty directory means no directory-installed packs. An explicitly configured missing/invalid directory fails startup rather than silently ignoring an installation. An invalid installed pack also fails startup; there is no partially accepted catalog.

After restart, use the existing authenticated `GET /extensions` catalog with a user permitted to access it and confirm the exact extension ID/version in both applications. Catalog presence proves local discovery, not fleet-wide agreement. The Modeler continues to preserve imported JVM Action configuration; configure `config.extensionInvocation` using the [existing runtime contract](extensions-phase-3-spec.md) until visual authoring is delivered.

## Format and dependency rules

The generated UTF-8 `action-pack.properties` uses these fixed keys:

```properties
formatVersion=1
id=org.acme.customer
version=1.0.0
runtimeApiVersion=1
jarCount=1
jar.1.path=lib/easybpm-action-pack-1.0.0.jar
jar.1.sha256=<generated lowercase SHA-256>
```

The checksum placeholder above is documentation, not a valid installable manifest. One pack describes one exact extension version, with one or more Actions. Versions are numeric `major.minor.patch`; latest-version substitution is never used. The manifest and complete `lib/*.jar` inventory must agree, including dependencies. Extra files in installed version folders, symlinks, path escapes, duplicate/case-colliding paths, unsupported versions and checksum mismatches are rejected.

All directory packs are statically verified before any new pack provider is constructed. Applications copy bounded JAR bytes into private temporary snapshots, verify their checksums, inspect class/resource entries and load only those snapshots. Later host-file changes cannot silently replace the verified code; changes take effect after restart. Snapshots and classloaders are released on normal shutdown and failed loading; hard process/host termination can leave temporary files for ordinary operator cleanup.

Each pack has a parent-first classloader. Different exact pack versions can keep private dependency/provider classes separate, while application SDK/platform classes remain authoritative. Parent-provided libraries take precedence; this does not promise arbitrary dependency version overrides. Use your own package namespace and explicit pack-classloader resource lookup when an integration library needs it. Do not bundle SDK, Kotlin, EasyBPM backend/worker or shared framework classes. The verifier rejects protected namespaces, undeclared JAR `Class-Path` dependencies, JAR indexes and ambiguous duplicate classes within one pack, including protected multi-release classes. Existing explicit-classpath installations remain supported, but do not install the same identity through both mechanisms.

JAR manifests and signature `.SF` metadata are checked before the Java manifest reader or signature verifier runs, so malformed attributes cannot leak into warning logs. Duplicate headers, repeated named sections, malformed UTF-8 and invalid folding are rejected with `PACK_JAR_INVALID`; physical lines must be terminated with LF/CRLF and fit the JDK reader's 512-byte limit. This deliberately rejects repeated sections that the JDK might otherwise merge. Valid distinct sections and byte-folded Unicode values remain supported.

Format 1 supports ordinary detached JAR signatures, as generated by default `jarsigner`. Embedded signed content (the optional `jarsigner -internalsf` mode), non-DER signature envelopes and unsupported signature structures are rejected before JDK verification. The loader checks the bounded envelope structure to enforce this profile; Java remains responsible for cryptographic signature verification. Signatures are never stripped, and accepting a signed pack does not establish publisher trust.

Limits: 100 directory packs, 32 JARs per pack, 64 KiB pack manifest, 64 MiB per compressed JAR, 256 MiB total JAR snapshot bytes. JAR inspection permits at most 20,000 entries per JAR, 64 MiB per expanded entry (64 KiB for JAR manifests, signature metadata/blocks and provider registration), and 256 MiB expanded bytes across the installed inventory. These limits reject rather than truncate code or workflow data. Directory and legacy installations together remain subject to the SDK's 100-package limit.

Failures use fixed `PACK_*` codes instead of arbitrary manifest/provider exception text. Check format, inventory, runtime API, dependencies and checksums before retrying startup. Checksums detect changed content; a manifest and checksum supplied together are not a signature or code approval. Installed code has ordinary JVM/OS privileges.

## Upgrade and removal

Build a new immutable version, retain the exact versions required by active/retryable invocations, distribute consistently and coordinate restart. Never overwrite an installed release, silently select latest, remove needed packages or delete invocation state. Application snapshots make a running process stable, not an automated fleet rollout. Follow the runtime guide for idempotency keys, unknown external outcomes, manual retries and rollback constraints.

```mermaid
flowchart LR
    Developer[Edit Action logic] --> Build[One build command]
    Build --> Pack[Versioned ZIP and checksums]
    Pack --> Operator[Review and extract approved pack]
    Operator --> Directory[Read-only extensions directory]
    Directory --> Backend[Backend startup verification]
    Directory --> Worker[Worker startup verification]
    Backend --> Catalog[Existing authenticated catalog]
    Worker --> Catalog
    Worker --> Execute[Explicitly enabled Action runtime]
```
