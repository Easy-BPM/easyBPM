# EasyBPM Action Pack tooling

This local Java 21 tooling distribution creates a standalone Java Action project and packages reviewed extension/dependency JARs. It does not publish artifacts or install executable code into a running server.

Build the distribution from the EasyBPM repository:

```text
./gradlew.bat :action-pack-tools:installDist
```

Use `action-pack-tools/build/install/action-pack-tools/bin/action-pack-tools.bat` on Windows, or the sibling `action-pack-tools` script on POSIX:

```text
action-pack-tools init my-customer-action --id org.acme.customer --version 1.0.0
```

The directory must not already exist. The starter includes the matching local SDK, tooling JARs and the repository's Gradle wrapper; it does not resolve an unpublished SDK from Maven. Only Java 21 is needed apart from Gradle's first-use distribution download. Keep the tooling and SDK from the same reviewed release together.

In the generated directory, implement `src/main/java/com/example/actionpack/Action.java`, then run:

```text
./gradlew.bat test actionPack
```

This generates the provider and ServiceLoader registration, compiles/tests the Action, and packages the Action JAR and ordinary `implementation` runtime dependencies. The default sample preserves nested JSON and explicit null. Metadata lives in `gradle.properties` and `tooling/provider.java.template`; no manual service resource or checksum editing is required.

Output is `build/action-packs/<id>/<version>/action-pack.properties`, `lib/*.jar`, and `build/action-packs/<id>-<version>.zip`. **Extract the ZIP into a separate clean extensions root**; do not point EasyBPM at this mixed build-output directory, which also contains a transfer ZIP. Mount that installed root read-only in every backend/worker replica and restart. Keep the existing runtime feature flag explicit.

For an independently built JAR directory:

```text
action-pack-tools pack compiled-jars --id org.acme.customer --version 1.0.0 --output pack-output
action-pack-tools verify pack-output/org.acme.customer/1.0.0
```

`pack` reads only flat JAR inputs, generates SHA-256 inventory, statically verifies it, and refuses to replace an existing release directory/ZIP. A failed verification does not publish a partial release. `verify` performs static inspection only and never initializes providers. The generated Gradle task may replace its own generated build output; installed immutable releases must use new versions.

Manifest version 1 uses `formatVersion`, `id`, `version`, `runtimeApiVersion`, `jarCount` and `jar.N.path`/`jar.N.sha256` (N starts at 1). ID and numeric version follow the current SDK rules. The shared verifier enforces the documented path/inventory/size/protected-class rules before provider loading. JARs must not contain SDK, Kotlin, EasyBPM or shared framework classes. SDK/platform classes remain parent-owned; pack loaders are not a security sandbox.

All command errors have a nonzero exit code and fixed diagnostics. Run `action-pack-tools --help` for command syntax. Checksums detect changed bytes; they do not establish code trust or digital signatures. No credentials belong in manifests, source, outputs or logs.
