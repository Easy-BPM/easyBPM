# Your EasyBPM Action Pack

Requires Java 21. The matching SDK, build tooling and Gradle wrapper were copied from the reviewed EasyBPM tooling distribution; this project does not depend on EasyBPM core or an unpublished Maven artifact. Gradle may download its own distribution on first use.

1. Edit `src/main/java/com/example/actionpack/Action.java` to implement your integration.
2. Set `packId` and the immutable numeric `packVersion` in `gradle.properties` before releasing. For additional Actions, configuration or fields, edit `tooling/provider.java.template`.
3. Run `./gradlew test actionPack` (Windows: `./gradlew.bat test actionPack`). The generated provider/SPI registration, contract smoke test, dependency inventory and checksums are automatic.
4. Review the directory and ZIP in `build/action-packs`. Transfer the ZIP, then extract its `<id>/<version>` contents into the operator-owned extensions root on **every backend and worker replica**. Mount it read-only and restart those applications. Use the existing authenticated catalog to verify local discovery.

The SDK is compile-only and is never packaged in the Action JAR. Declare third-party integration libraries as normal Gradle `implementation` dependencies; their resolved runtime JARs join the pack. SDK, Kotlin, EasyBPM and shared platform/framework classes must not be bundled; pack verification rejects prohibited classes. Parent-provided SDK/platform libraries remain authoritative. Different exact pack versions have separate loaders but this is not a hostile-code sandbox.

Action execution remains disabled unless operators explicitly enable the existing runtime in both applications. Discovery can initialize trusted provider code even with execution disabled. Only install reviewed code: checksums detect accidental changes and are not signatures. Do not place packs in user-upload/document directories.

Use a new version for each release and retain exact artifacts required by active or retryable work. Never replace an installed version in place. This project's generated build output can be rebuilt; that does not authorize overwriting an installed release. Restart is required; there is no upload API or hot reload. Use stable invocation IDs for external side effects and preserve the runtime's manual-retry semantics.
