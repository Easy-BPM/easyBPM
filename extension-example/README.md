# Customer JVM Extension example

This independently packaged Java 21 JAR depends only on the standalone `extension-sdk` and Kotlin standard library. Backend and worker have **no production dependency on this example**; they discover operator-approved providers from their runtime classpaths. No Maven/npm artifact is published.

```text
./gradlew.bat :extension-sdk:build :extension-example:build
```

Artifacts are `extension-sdk/build/libs/extension-sdk-0.1.0-experimental.jar` and `extension-example/build/libs/extension-example-1.0.0.jar`. The example JAR includes the normal Java service registration resource `META-INF/services/com.easy.bpm.extensions.sdk.ExtensionPackageProvider`, pointing to `org.example.easybpm.CustomerExtensionProvider`. Its packaging test builds the actual JAR, loads the provider in a separate child classloader and executes the SDK contract while sharing SDK types with the parent.

| Contract | Value |
|---|---|
| Extension/version | `org.example.customer` / `1.0.0` |
| Schema/runtime API | `2` / `1` |
| Action/kind | `transform` / `jvm` |
| Optional configuration | `prefix:string`, `credential:secret-reference` |
| Required inputs | `customer:json`, `amount:number`, `enabled:boolean` |
| Required outputs | `customer:json`, `amount:number`, `enabled:boolean`, `invocation-id:string` |

The Action copies an object customer and adds `display-label` using the optional prefix plus its string `name`. Without prefix it preserves the customer data; JSON null/non-object values remain valid JSON. Amount is returned without numeric conversion, including BigDecimal/BigInteger precision. False, zero, empty strings and nested arrays/null remain typed. The invocation ID is returned as a normal output to demonstrate stable execution identity. If credential configuration is present, only `context.secret("credential")` is called; the resolved value is neither logged nor returned. This sample does not call a real external service.

## Operator installation

The simpler recommended installation is now a versioned [Action Pack](../docs/action-packs.md). Package this existing example without editing its code:

```powershell
./gradlew.bat :extension-example:build :action-pack-tools:installDist
./action-pack-tools/build/install/action-pack-tools/bin/action-pack-tools.bat pack extension-example/build/libs --id org.example.customer --version 1.0.0 --output build/example-action-packs
```

Review the ZIP, then extract its `org.example.customer/1.0.0` directory into a clean extensions root used by backend and worker. Use the guide's read-only Compose overlay or `EASYBPM_EXTENSIONS_DIRECTORY` and standard `java -jar`. Restart all affected replicas. For a new integration, the tooling `init` command creates a standalone starter with automatic registration and packing.

### Legacy explicit-classpath installation

Review/trust the code, build it, record the JAR SHA-256 and install the same immutable version on **every backend and worker replica**. Put the approved JAR and its extra dependencies (if any) in a controlled directory such as `approved-extensions`. SDK types must come from the application's matching SDK; do not package a second/shaded copy. This example needs no extra library beyond the Kotlin standard library already shipped by EasyBPM.

Spring Boot's ordinary `java -jar` launcher does **not** automatically scan an arbitrary extension directory. Launch the executable Boot JAR with the included PropertiesLauncher and explicit loader path. From the repository root, after building the application's executable JARs, a local command pattern is:

```text
java -Dloader.path=approved-extensions -cp build/libs/bpm-0.1.5-beta.2.jar org.springframework.boot.loader.launch.PropertiesLauncher --easybpm.extensions.runtime.enabled=true
java -Dloader.path=approved-extensions -cp worker/build/libs/worker-0.1.5-beta.2.jar org.springframework.boot.loader.launch.PropertiesLauncher --easybpm.extensions.runtime.enabled=true
```

Adjust artifact names to your release. Copy only approved external package JARs into the loader directory; keep it outside user-upload locations. Normal database/RabbitMQ/secret configuration is still required; use existing secret/environment configuration rather than shell literals. The runtime feature is disabled by default and must be enabled in both processes. Restart all replicas after installation; there is no hot reload or installation endpoint. Verify the exact descriptor in the authenticated catalog and run the documented local example/health checks before admitting new work. Operators must verify binary checksums separately because descriptor fingerprints are not binary signatures.

Missing/mismatched package versions must be remediated with the same approved exact artifacts. Never overwrite a released version with different code or silently substitute latest. Keep packages required by active/retryable invocations installed until those invocations are safely consumed or explicitly retired. To roll back, stop admitting new JVM Action starts, retain ledger records and restore a compatible runtime/package set; do not drop invocation tables or assume an older binary understands schema 2.

## Execution, secrets and retries

Custom Actions use the documented `config.extensionInvocation` runtime contract in BPMN, not phase-2 HTTP Action metadata. The Modeler does not yet offer generic JVM Action configuration. Backend pins descriptor/config/input/output mappings; the worker executes; backend alone applies outputs and advances the process. Rabbit messages identify the durable invocation/attempt rather than carrying full request data.

Configuration secret references accept only active workspace `@secret:NAME` values declared by that configuration field. Literal credentials, private/personal references and `$ENV` interpolation are not supported by this runtime contract. Resolved secrets never belong in outputs, snapshots, logs or exception messages. Trusted installed code still has normal JVM/OS privileges; the SDK is not a sandbox.

Use `context.invocationId` as the external idempotency key on all outbound side effects. Manual retry keeps that identity and pinned inputs but increments attempt. Do not implement hidden automatic retries that can duplicate external effects. Deadline/interruption is best-effort; a worker crash or ignored cancellation can leave an external result unknown. Late results cannot advance the process, but the original external effect may still occur. Explicit retry after an unknown outcome therefore requires operational judgment. Wrong output/config/size failures require remediation/new input or process, rather than blind retry.

Runtime bounds and invocation reliability are local protections. Complete global payload protection (#56), load/capacity validation and self-managed operational rehearsal remain production prerequisites.
