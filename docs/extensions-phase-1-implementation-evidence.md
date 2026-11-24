# Extensions foundation — implementation evidence

Source: [#94](https://github.com/Easy-BPM/easyBPM/issues/94), parent [#93](https://github.com/Easy-BPM/easyBPM/issues/93). Implemented against [approved specification](extensions-phase-1-spec.md), 2026-11-24. Next role: independent easybpm_qa. This document is developer evidence, not a QA approval.

## Delivered

- Standalone `extension-sdk` JVM/Java 21 library with no Spring/backend dependency; data-only descriptor/action/field contracts and deterministic bounded validation.
- Operator-supplied `ExtensionDescriptorProvider` backend integration, immutable startup snapshot, exact version lookup, numeric ordering, duplicate/invalid/capacity rejection and bundled HTTP metadata.
- Read-only `GET /extensions` and `GET /extensions/{id}/versions/{version}` with safe 400/404 errors and existing Modeler/Admin author permissions.
- SDK usage/lifecycle/limitations in [extension-sdk/README.md](../extension-sdk/README.md), Kotlin example and compiled Java consumer test.

No Flyway migration, runtime process write, RabbitMQ publication, credential resolution, dynamic loading, worker execution, Modeler/other frontend change, Client SDK implementation, external artifact publication, commit, push or PR was performed. The drawings describe the overall roadmap, not functionality silently included in this foundation.

## Acceptance mapping

| AC | Evidence |
|---|---|
| AC-1 | `JavaConsumerTest` compiles/runs SDK public constructors and static validation without Spring/backend; standalone SDK build passes. Kotlin usage is in README. |
| AC-2 | Five `ExtensionValidatorTest` cases cover all field types, forbidden input/output secret references, schema/kind/type, exact/max+1 metadata/IDs/collections, version aliases/qualifiers/overflow, duplicates, deterministic paths and sanitized bounded diagnostics. |
| AC-3 | Catalog tests reject invalid/duplicate registrations, 101 versions, and a serialized descriptor one byte over 1 MiB; 100 versions accepted. Startup configuration constructs the same validating catalog bean. |
| AC-4 | Catalog tests verify numeric version ordering, action order, accurate counts, missing exact versions, nested constructor-list mutation isolation and mutation refusal on returned descriptor collections. |
| AC-5 | Controller MockMvc checks safe 400 `INVALID_EXTENSION_REFERENCE` and 404 `EXTENSION_NOT_FOUND` plus serialization. |
| AC-6 | Two `ExtensionSecurityIntegrationTest` cases exercise the configured security chain with anonymous, portal, scoped-only, Modeler, Admin and a genuinely created/authenticated native bearer API client. Both endpoints are covered. |
| AC-7 | Bundled HTTP provider/API test verifies exact identity/version/action and configuration fields including credential reference type. Read paths depend only on the in-memory catalog. |
| AC-8 | Full backend test suite and worker compile pass; existing runtime/XML files and migrations unchanged. Existing security behavior has one added author-only route family; native bearer endpoint allowlist unchanged. |
| AC-9 | SDK README documents local artifact use, provider registration, rebuild/restart approval lifecycle, exact contracts and no-UI/no-executor/no-Client-SDK limitations; Java consumer is executable evidence. |
| AC-10 | Checks below; user-owned dirty changes preserved; independent QA requested separately. |

## Checks and environment

Java: explicit `JAVA_HOME=C:/Program Files/Java/jdk-21` (21.0.4). Gradle cache/Docker access required the environment-approved elevated tool run. PostgreSQL Testcontainers successfully ran; no Docker-unavailable scenario was counted as passed.

1. `./gradlew.bat :extension-sdk:test compileKotlin --console=plain`: **passed** backend/SDK/worker compilation (before new test files were added).
2. Normal `./gradlew.bat test :extension-sdk:build --console=plain`: could not finish because an existing generated `build/classes/kotlin/test/.../azureopenai` OneDrive/Windows directory could not be deleted. An initial incorrect test-only Jackson import was corrected; the generated-directory lock persisted. No normal build configuration was changed to work around this.
3. `./gradlew.bat -I .gradle/extensions-validation.init.gradle test :extension-sdk:build --console=plain`: **BUILD SUCCESSFUL**, 2m39s. The ignored local init script sets each project's generated build directory to `.gradle/extensions-validation`. Backend: **471 tests, 0 failures, 0 errors, 6 pre-existing skips**. New catalog: 5 passed; new real security integration: 2 passed. SDK: 6 passed (five Kotlin tests and one Java consumer). Worker compiles, with `:worker:test NO-SOURCE` because there are no worker test sources.
4. Final `./gradlew.bat -I .gradle/extensions-validation.init.gradle :extension-sdk:test --console=plain`: **BUILD SUCCESSFUL**, 6s, rerunning the last added SDK boundary assertions. No production changes followed the full baseline.
5. `git diff --check`: passed (existing CRLF normalization warnings only).

The six existing disabled backend cases are in `ProcessIntegrationTest` (one) and `WorkerIntegrationTest` (five), not new extension coverage. Existing compiler/Gradle deprecation warnings remain. Frontend checks are not applicable because no frontend files changed.

Fresh reports: `.gradle/extensions-validation/test-results/test`, `.gradle/extensions-validation/reports/tests/test`, and `extension-sdk/.gradle/extensions-validation/test-results/test`. These are ignored generated outputs. Normal builds still use the repository's normal output layout unless the local workaround init script is explicitly provided.

## Review hotspots and limitations

The descriptor SDK is experimental and supports only HTTP intent metadata, not custom executable actions yet. Approved providers are trusted backend distribution code; validation is not a sandbox. Catalog content is fixed until rebuild/restart and must match across replicas. Multiple exact versions are supported, but no latest alias exists. Metadata text remains plain data and future UI consumers must escape it. Global payload protection remains Epic #56. The standalone SDK does not parse arbitrary/untrusted JSON; its public typed descriptors are validated explicitly.

All pre-existing modified root files, local backups, documentation deletion, performance reports, QA artifacts and legacy modeler directory were preserved. The implementation adds only the SDK module, backend catalog/controller/security route, relevant tests and documentation.

## PR branch validation on current master

On 2026-11-24, the phase-1 files were isolated on `codex/94-extension-sdk-catalog`, based on `easyBPM/master` commit `5044b4547`. Only the phase-1 changes were transferred; unrelated source-branch commits and local edits were excluded. The three existing-file edits applied without conflicts and preserved the current release version.

`./gradlew.bat test :extension-sdk:build --console=plain` passed in the clean worktree with Java 21 and PostgreSQL Testcontainers, using the normal build directories (no init-script workaround needed): **571 backend tests, zero failures, zero errors, five existing skips; six SDK tests, all passed**. Worker compilation passed and worker tests remain NO-SOURCE. `git diff --cached --check` passed. The larger baseline reflects tests already present on the newer master, not additional feature scope.
