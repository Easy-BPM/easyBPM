# Action Packs implementation evidence

Objective: simplify trusted JVM Action setup for extension developers and self-managed operators. Branch `codex/action-pack-setup`; [PR #102](https://github.com/Easy-BPM/easyBPM/pull/102), based on merged runtime/client work at `6a24eefa1`. Contracts: [specification](action-packs-spec.md). User guide: [Action Packs](action-packs.md).

## Delivered scope

- Self-contained Java 21 tooling distribution with `init`, `pack`, `verify` and a standalone Java starter.
- Automatic provider/SPI registration, matching local SDK, contract smoke test, dependency inventory, checksums and versioned directory/ZIP generation.
- Application-native startup discovery with normal `java -jar`, private verified JAR snapshots, per-pack parent-first loaders and legacy classpath compatibility.
- Static validation of the whole directory inventory before provider initialization, bounded archive reads, exact descriptor identity/API checks and fixed error codes.
- Official image `/extensions` convention, optional read-only backend/worker Compose mounts, preserved execution-off defaults and repository-wrapper builds.
- Operator guide, architecture diagram, authenticated packaged-startup smoke and Linux CI workflow.

No API/BPMN/database migration or frontend behavior changes. Admin fleet status and generic Modeler authoring are follow-up scope. Presence of a pack does not enable Action execution. Discovery can initialize trusted provider code; checksums are not signatures or a sandbox. Parent application libraries remain authoritative and thread-context-classloader behavior is unchanged.

## Development and initial review evidence

On initial implementation `76353821611533282ad9c1ecf83cf2e148a764fb`:

- SDK loader targeted checks: 15 tests, zero failures/errors, one Windows symbolic-link privilege skip. Actual Windows root/lib junction checks executed and passed.
- Backend installation wiring: two tests passed, including explicit missing-directory failure and legacy/duplicate behavior.
- Existing broker runtime fixture: eight tests passed, including a directory-installed provider plus separate dependency through actual process API, PostgreSQL invocation ledger and RabbitMQ worker.
- Tooling: five tests passed, including independently built starter, installed dependency execution, binary CLI, tampering and junction-safe output handling.
- Backend/worker executable JARs and tooling distribution built successfully.
- `scripts/test-action-pack-install.ps1` passed for both actual executable applications: standard `java -jar`, security enabled, authenticated exact-version catalog and execution disabled. Test-owned PostgreSQL/processes were cleaned up.
- Compose validation confirmed `/extensions`, read-only mounts and execution disabled by default for both services.
- GitHub checks passed: Build and Test, Action Packs, TypeScript SDK and Qodana. Static-analysis annotations require scope review rather than being treated as functional approval.

Initial independent review corrected BUG-PACK-1 (Windows junction/reparse traversal) and BUG-PACK-2 (startup exceptions omitted the fixed reason code). QA retested both successfully. It then confirmed BUG-PACK-3: duplicate JAR manifest attributes could cause the JDK parser to log raw attribute names. The formal gate for that source is **CHANGES_REQUESTED**; a strict bounded preflight parser and fresh review are required.

The recovered initial full local baseline was not wholly green: backend 592 tests with one PostgreSQL container-startup failure and six skips; worker 19 passed; JVM SDK 30 tests with one host privilege skip; tooling five passed; external example one passed. The backend failure was in existing `TaskSlaMigrationTest` container startup, not a business assertion. The backend skips comprise five pre-existing disabled worker scenarios and the opt-in TypeScript integration fixture. A final full baseline must be rerun after the manifest fix, without concurrent heavyweight image builds.

Final source, container checks and independent verdict will be recorded below after completion. No merge, registry publication or production deployment has occurred.

## Manifest diagnostic correction

BUG-PACK-3 was corrected by replacing the preflight call to the JDK manifest parser with bounded raw-byte validation. It unfolds physical lines before UTF-8 decoding, validates case-insensitive headers and named sections, rejects duplicates/ambiguous sections and Class-Path expansion, and never globally suppresses Java logging. The compatibility policy is documented in the guide.

Developer retest: `:extension-sdk:test --tests '*ActionPacksTest' :extension-sdk:jar` passed; 17 tests, zero failures/errors, one existing Windows symlink-privilege skip. Fresh Java subprocesses captured actual stdout/stderr for malformed-manifest `verify` and `open` cases; no canary text or provider initialization escaped. Valid folded Unicode and distinct named sections still loaded. Independent retest and the final full baseline remain pending.

The initial implementation's two official Docker images were built from their actual Dockerfiles and passed read-only mount, default `/extensions`, authenticated exact-pack catalog, application-argument forwarding and SIGTERM shutdown checks (exit 143 for both). The final SDK fix requires rebuilt artifacts and a repeated final-source container check before completion.

Independent retesting of the first manifest correction found the same diagnostic path in signed JAR `.SF` metadata. The follow-up fix applies bounded validation to case-insensitive signature metadata before JDK verification, rejects ambiguous aliases and retains original signatures. Developer checks passed with 19 loader tests, zero failures/errors and the same one host privilege skip. The genuine signed provider and signed private dependency executed successfully; fresh-JVM tampered-signature tests rejected before provider initialization without raw log text, and exact 64 KiB/+1 metadata bounds passed. QA independently reproduced the valid signed control and confirmed that the original signature canary is now rejected quietly. The final full independent baseline and verdict still remain pending.

The final format-1 profile explicitly supports standard detached DER JAR signatures and rejects embedded signed content before JDK parsing. Bounded envelope inspection enforces that profile without interpreting certificate/signature semantics, stripping signatures, or replacing JDK cryptographic validation. Only untouched standard signing-tool outputs were needed for its controls. Final developer loader checks: 22 tests, zero failures/errors, one host symlink-privilege skip; signed RSA provider plus dependency executed, EC and DSA controls executed, and an untouched valid `jarsigner -internalsf` archive was rejected as unsupported before provider initialization. The guide/specification document this compatibility boundary.
