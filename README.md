# Gradle Extra Cache

Reference repository demonstrating how a Gradle task can interact directly with Gradle's **local and remote build cache** (`BuildCacheController`) and **Virtual File System** (`FileSystemAccess`) inside a task action, instead of relying solely on Gradle's default task-level `@CacheableTask` caching.

> [!WARNING]
> This is an experimental reference implementation for a conference talk, not a supported library. It relies on Gradle internal APIs and reflection (tested with **Gradle 9.9.0**) that may break in future Gradle releases.

## Why cache inside a task action?

Gradle's standard `@CacheableTask` includes the full task/plugin classloader classpath hash in every cache key. Whenever unrelated build logic changes, every cached task output is invalidated—even when the external tool (like Metalava) and its inputs have not changed.

This project demonstrates an alternative pattern using [Metalava](https://android.googlesource.com/platform/tools/metalava/) API signature generation (`:lib:generateApi`) as a concrete example:

- **Classloader-independent cache keys:** Computes a 128-bit `BuildCacheKey` from explicit scalar inputs and normalized input trees without hashing the Gradle plugin classpath.
- **VFS-backed hashing & restoration:** Reuses Gradle's `FileSystemAccess` precomputed Merkle hashes for files/directories and records unpacked outputs back into the VFS.
- **Local & remote cache support:** Delegates archiving, unpacking, and transfer to Gradle's `BuildCacheController`, so both local and configured remote caches work automatically.
- **Standard Gradle CLI flags (configuration-cache compatible):** Respects `--no-build-cache`, `--rerun-tasks`, per-task `--rerun`, and `-Dorg.gradle.caching.debug=true`.
- **Build Scan / Develocity visibility:** Emits synthetic `ExecuteTaskBuildOperationType`, `SnapshotTaskInputsBuildOperationType`, and `ExecuteTaskActionBuildOperationType` build operations so Build Scans report per-unit `FROM-CACHE` hits, avoidance savings, cache keys, and pack/unpack operations.

## Project structure

- `my-plugins/` — Included build providing the caching infrastructure and sample plugin:
  - [`WorkerCacheBuildService.kt`](my-plugins/src/main/kotlin/my/plugins/workercache/WorkerCacheBuildService.kt) — Shared `BuildService` that acquires Gradle's `BuildCacheController`, `FileSystemAccess`, `Deleter`, `BuildOperationRunner`, `WorkExecutionTracker`, and `StartParameter`.
  - [`WorkerCache.kt`](my-plugins/src/main/kotlin/my/plugins/workercache/WorkerCache.kt) — Computes VFS-backed cache keys, loads/stores via `BuildCacheController`, and handles Gradle cache flags.
  - [`SyntheticTaskBuildOperations.kt`](my-plugins/src/main/kotlin/my/plugins/workercache/SyntheticTaskBuildOperations.kt) — Emits synthetic build operations so Gradle Build Scans / Develocity report per-unit `FROM-CACHE` hits, keys, and pack/unpack operations.
  - [`InputTreeSpec.kt`](my-plugins/src/main/kotlin/my/plugins/workercache/InputTreeSpec.kt), [`OutputTreeSpec.kt`](my-plugins/src/main/kotlin/my/plugins/workercache/OutputTreeSpec.kt), [`WorkerCacheEntity.kt`](my-plugins/src/main/kotlin/my/plugins/workercache/WorkerCacheEntity.kt), [`WorkerCacheOutcome.kt`](my-plugins/src/main/kotlin/my/plugins/workercache/WorkerCacheOutcome.kt) — Data types for cache inputs, outputs, `CacheableEntity`, and cache outcomes (`HIT`, `MISS_STORED`, `MISS_UNCACHED`).
  - [`MetalavaTask.kt`](my-plugins/src/main/kotlin/my/plugins/MetalavaTask.kt) — `@DisableCachingByDefault` task that executes Metalava inside `WorkerCache.executeCached`.
  - [`MyProjectPlugin.kt`](my-plugins/src/main/kotlin/my/plugins/MyProjectPlugin.kt) — Registers `WorkerCacheBuildService` and wires `:generateApi` for Java/Kotlin projects.
  - [`MetalavaTaskFunctionalTest.kt`](my-plugins/src/test/kotlin/my/plugins/MetalavaTaskFunctionalTest.kt) & [`WorkerCacheFunctionalTest.kt`](my-plugins/src/test/kotlin/my/plugins/WorkerCacheFunctionalTest.kt) — Parallel JUnit 5 Gradle TestKit suites covering local/remote caching, checkout relocation, plugin-classpath changes, CLI flags, debug logging, and synthetic build operations.
- `lib/` — Sample Kotlin library module applying `MyProjectPlugin` to generate `lib/api/current.txt`.
- `gradle/gradle-daemon-jvm.properties` — Gradle Daemon JVM Toolchain criteria (JDK 25 with Foojay auto-provisioning).

## Try it locally

```bash
# 1. Generate the API signature file (cold miss -> runs Metalava and stores in local build cache)
./gradlew :lib:generateApi

# 2. Delete the generated output and re-run (restores from cache; prints HIT)
rm -rf lib/api && ./gradlew :lib:generateApi

# 3. Inspect cache key calculation and hit/miss details
rm -rf lib/api && ./gradlew :lib:generateApi -Dorg.gradle.caching.debug=true

# 4. Force recomputation while still storing fresh cache entries
./gradlew :lib:generateApi --rerun

# 5. Bypass both cache lookup and store
rm -rf lib/api && ./gradlew :lib:generateApi --no-build-cache

# 6. Run the functional test suite (parallel JUnit 5)
./gradlew :my-plugins:test
```

### Optional: Remote GCP Build Cache

By default, builds use Gradle's local build cache only. To test against a Google Cloud Storage remote build cache via [`androidx.build.gradle.gcpbuildcache`](settings.gradle.kts), set both `GCP_PROJECT` and `GCP_BUCKET`:

```bash
GCP_PROJECT=<your-gcp-project> GCP_BUCKET=<your-gcs-bucket> ./gradlew :lib:generateApi
```

## Gradle internals & reflection notes

This prototype reaches into three Gradle internals that are not part of Gradle's public API:

1. `DefaultBuildServicesRegistry.services` ([`WorkerCacheBuildService.kt`](my-plugins/src/main/kotlin/my/plugins/workercache/WorkerCacheBuildService.kt)) — retrieves build-scoped internal services (`BuildCacheController`, `FileSystemAccess`, `Deleter`, `BuildOperationRunner`, `WorkExecutionTracker`, `StartParameter`).
2. `BuildCacheLoadResult.getResultingSnapshots()` ([`WorkerCache.kt`](my-plugins/src/main/kotlin/my/plugins/workercache/WorkerCache.kt)) — invoked via `Method` to avoid a return-type descriptor mismatch caused by `gradleApi()` relocating Guava's `ImmutableSortedMap`.
3. `DefaultWorkExecutionTracker.operationListener.runningTasks` ([`SyntheticTaskBuildOperations.kt`](my-plugins/src/main/kotlin/my/plugins/workercache/SyntheticTaskBuildOperations.kt)) — registers synthetic `ExecuteTaskBuildOperationType` operation IDs so Gradle's work execution tracker stays balanced when emitting synthetic Build Scan task operations.

## License

Licensed under the [Apache License, Version 2.0](LICENSE).
