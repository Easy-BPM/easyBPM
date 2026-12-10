# Independent QA — Action Pack setup

Reviewed implementation: `76353821611533282ad9c1ecf83cf2e148a764fb`, with a fresh source/compiled-probe retest of the initial manifest fix at `25233d3eae7254a212b1348973b1b2a36e670cbf`; branch `codex/action-pack-setup`, base `6a24eefa1caa40173e02e411c823f72a27fb03bb`. Source objective: simplify trusted JVM extension setup. Contract: [Action Pack specification](action-packs-spec.md), AC-1–AC-8. Review resumed on 2026-12-09 after the previous execution session was interrupted. QA changed no production or test source.

## Blocking finding

**BUG-PACK-3 — P2 — AC-3, AC-8 / FR-11: JDK manifest parsing logs unvalidated manifest text.**

`extension-sdk/.../ActionPacks.kt`, `inspectJar`, calls `jar.manifest` to inspect `Class-Path`. A JAR manifest with a duplicate attribute causes the JDK `java.util.jar.Attributes.read` implementation to log the attribute name directly to stderr. This bypasses the new fixed-code diagnostic policy even during static verification, before any provider is initialized.

Independent reproduction against the frozen SDK artifact:

1. Create a JAR with `META-INF/MANIFEST.MF` containing `Manifest-Version: 1.0`, followed by `SECRET_CANARY: one` and `SECRET_CANARY: two` in the same section; include the normal provider service registration resource.
2. Place it in an otherwise valid versioned pack and generate its correct SHA-256 manifest entry.
3. Call the public `ActionPacks.verifyPack` API and capture process stderr.

Actual result: static verification succeeds and emits `WARNING: Duplicate name in Manifest: SECRET_CANARY`, followed by additional JDK warning text. The compiled probe reproduced this on both 2026-12-08 and 2026-12-09. Probe artifacts are retained only under ignored `build/qa-action-pack-probes/ManifestProbe.java` and its generated fixtures.

The initial fix at `25233d3e` resolves the original `META-INF/MANIFEST.MF` reproduction: independent retest returns `PACK_JAR_INVALID` without the canary. However, the same finding remains **unresolved for JAR signature metadata**. A genuine signed provider JAR first loads successfully as a positive control. After inserting duplicate `SECRET_CANARY` attributes into its `META-INF/QA.SF` signature file, preserving a valid main manifest and regenerating the pack checksum, static verification succeeds; loading invokes the JDK `SignatureFileVerifier`, which parses `.SF` bytes through `java.util.jar.Manifest`. It emits `WARNING: Duplicate name in Manifest: secret_canary` before the pack is rejected with `PACK_PROVIDER_INVALID`. This was independently reproduced against rebuilt SDK SHA-256 `29FC6BD0444B77B33FB3559B9FEC1D877D45D554207DD00BAD86DCB26C624E09`. The owned, ephemeral `keytool`/`jarsigner` fixture and `SignedManifestProbe.java` remain only under ignored build output.

Expected: malformed/duplicate JAR manifest and signature-manifest attributes fail with a bounded platform-owned code before a parser can emit arbitrary metadata text. Extend bounded static validation to signature `.SF` metadata before JDK signature verification can parse it; preserve valid signed dependencies. Do not globally suppress logging. Add a regression that captures stdout/stderr/JDK logging and checks that the canary is absent, including case-insensitive duplicate attribute names and continued/sectioned forms as appropriate. Preserve rejection of undeclared `Class-Path` dependencies.

## Earlier findings retested on this implementation

| Identifier | Original defect | Retest evidence |
| --- | --- | --- |
| BUG-PACK-1, P2 / AC-3 | Windows NTFS directory junctions were accepted because `isDirectory(NOFOLLOW_LINKS)` is true and `isSymbolicLink` is false for a junction. | Independent actual NTFS `lib` junction probe now returns `PACK_LAYOUT_INVALID`. Source uses `BasicFileAttributes` and rejects reparse `isOther` directories. The developer added real junction regressions for runtime and tooling output/cleanup. |
| BUG-PACK-2, P2 / AC-3, AC-8 | The original exception had a code property but a generic message, so ordinary Spring startup logs omitted the useful reason code. | Compiled known/unknown-reason canary probe passes. Independent actual backend `java -jar` with an invalid checksummed pack exits unsuccessfully and logs `Action Pack rejected: PACK_CHECKSUM_MISMATCH`; an owned temporary PostgreSQL container was removed afterward. |

During in-progress review, expanded ZIP entry budgets, nonempty directory entries and modular dependency `module-info.class` handling were also raised and corrected before the frozen implementation. These are not unresolved findings here.

## Independent checks and recovered results

QA started the complete affected-module baseline against the frozen source on 2026-12-08:

```text
./gradlew.bat :test :worker:test :extension-sdk:build :extension-example:build :action-pack-tools:build --rerun-tasks --console=plain
```

The parent command's final console result was not recovered after the interruption. Fresh XML reports were inspected on resume; they establish the following results and must not be summarized as an entirely passing baseline:

| Module | Tests | Failures | Errors | Skipped |
| --- | ---: | ---: | ---: | ---: |
| Backend | 592 | 1 | 0 | 6 |
| Worker | 19 | 0 | 0 | 0 |
| Extension SDK | 30 | 0 | 0 | 1 |
| External JVM example | 1 | 0 | 0 | 0 |
| Action Pack tools | 5 | 0 | 0 | 0 |

The backend failure is the existing `TaskSlaMigrationTest`: its separate `postgres:16-alpine` container failed the Testcontainers startup/inspection deadline before reaching the migration assertion. This is an infrastructure failure, not a confirmed Action Pack regression. It still requires a successful retest before a final approval. Backend skips comprise five pre-existing disabled worker scenarios and the intentionally opt-in Node Client SDK integration fixture. The SDK skip is the POSIX-style symlink test because this Windows host did not grant symlink creation; the actual NTFS junction tests did execute.

The worker report confirms the new directory-installed provider and separate dependency executed through the actual process API, PostgreSQL ledger, RabbitMQ and worker, preserving typed nested JSON and the stable invocation ID. Existing legacy provider/runtime and HTTP worker paths also passed. SDK tests cover preflight before provider initialization, exact identities/versions, parent resource separation, private dependency loading and immutable lazy snapshots, protected classes, archive/path restrictions and payload boundaries. Tooling tests build a generated standalone Java project outside the repository graph, add and consume a separate dependency JAR, invoke the binary CLI, and check output/cleanup junction handling.

The coordinator separately reported successful positive packaged backend/worker authenticated catalog smoke tests using standard `java -jar`, exact `org.example.customer@1.0.0`, and execution disabled. Prior positive smoke logs are under ignored `build/action-pack-smoke/d73b648c886d`. QA's own repeated positive smoke was started before interruption; its final session result was not recovered and is not counted as an additional independent pass. The coordinator is completing actual Docker read-only mount and signal checks; their final results are pending in this report.

## Handoff and retest

Next role: `easybpm_developer`. Correct BUG-PACK-3 without changing runtime semantics, retain its identifier and add meaningful malformed-manifest/no-log-leak regressions. Then return the new exact source revision for a fresh independent review and affected-module baseline. Rerun the original compiled manifest canary, preserve the junction/fixed-startup-code regressions, obtain a passing migration-container retest, and finish official container/read-only mount/shutdown evidence. Existing green checks alone do not close the reproduced diagnostic defect.

No frontend source/API contract, database migration or persisted BPMN change is part of this delivery. This review does not certify hostile-code isolation, fleet-wide version agreement, hot reload, capacity or production deployment. Trusted provider initialization remains possible even while Action execution is disabled.

CHANGES_REQUESTED
