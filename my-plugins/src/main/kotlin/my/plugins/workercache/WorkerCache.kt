package my.plugins.workercache

import java.lang.reflect.Method
import java.time.Duration
import org.gradle.api.internal.TaskInternal
import org.gradle.api.logging.Logging
import org.gradle.caching.BuildCacheKey
import org.gradle.caching.internal.SimpleBuildCacheKey
import org.gradle.caching.internal.controller.BuildCacheController
import org.gradle.caching.internal.controller.service.BuildCacheLoadResult
import org.gradle.caching.internal.origin.OriginMetadata
import org.gradle.internal.execution.WorkExecutionTracker
import org.gradle.internal.file.Deleter
import org.gradle.internal.file.TreeType
import org.gradle.internal.hash.Hashing
import org.gradle.internal.snapshot.FileSystemSnapshot
import org.gradle.internal.vfs.FileSystemAccess

class WorkerCache(
    private val controller: BuildCacheController,
    private val vfs: FileSystemAccess,
    private val deleter: Deleter,
    private val workExecutionTracker: WorkExecutionTracker,
    private val buildScanOperations: SyntheticTaskBuildOperations,
    private val buildCacheEnabled: Boolean = controller.isEnabled,
    private val rerunTasks: Boolean = false,
    private val buildCacheDebugLogging: Boolean = false,
) {
    val isEnabled: Boolean
        get() = buildCacheEnabled && controller.isEnabled

    /**
     * Executes a unit of computation backed by Gradle's local + remote build cache, delegating
     * synthetic build-operation reporting for Build Scans / Develocity to [buildScanOperations].
     */
    fun executeCached(
        identity: String,
        workerClass: Class<*>,
        scalarInputs: Map<String, String>,
        inputTrees: List<InputTreeSpec>,
        outputs: List<OutputTreeSpec>,
        displayName: String = identity,
        action: () -> Unit,
    ): WorkerCacheOutcome {
        val entity = WorkerCacheEntity(identity, displayName, outputs)
        val currentTask = workExecutionTracker.currentTask.orElse(null)

        return buildScanOperations.executeTask(
            identity = identity,
            displayName = displayName,
            taskClass = workerClass,
            currentTask = currentTask,
        ) {
            val rerunReason = resolveRerunReason(currentTask)

            if (!isEnabled) {
                if (buildCacheDebugLogging) {
                    LOGGER.lifecycle(
                        "[{}] Worker build cache disabled (skipping lookup and store)",
                        identity,
                    )
                }
                prepareOutputsForExecution(outputs)
                runAction(action)
                recordBuildCacheDisabled(rerunReason)
                return@executeTask WorkerCacheOutcome.MISS_UNCACHED
            }

            val key = snapshotInputs(scalarInputs, outputs) {
                computeKey(workerClass, scalarInputs, inputTrees, identity = identity)
            }

            if (rerunReason == null) {
                val origin = loadWithOrigin(key, entity, outputs)
                if (origin != null) {
                    if (buildCacheDebugLogging) {
                        LOGGER.lifecycle(
                            "[{}] Worker build cache HIT for key {} (origin build: {})",
                            identity,
                            key.hashCode,
                            origin.buildInvocationId,
                        )
                    }
                    recordCacheHit(origin)
                    return@executeTask WorkerCacheOutcome.HIT
                }
                if (buildCacheDebugLogging) {
                    LOGGER.lifecycle("[{}] Worker build cache MISS for key {}", identity, key.hashCode)
                }
            } else if (buildCacheDebugLogging) {
                LOGGER.lifecycle(
                    "[{}] Worker build cache lookup skipped for key {}: {}",
                    identity,
                    key.hashCode,
                    rerunReason,
                )
            }

            prepareOutputsForExecution(outputs)
            val elapsed = runAction(action)
            store(key, entity, outputs, elapsed)
            if (buildCacheDebugLogging) {
                LOGGER.lifecycle(
                    "[{}] Worker build cache stored entry for key {}",
                    identity,
                    key.hashCode,
                )
            }
            recordExecuted(rerunReason)
            WorkerCacheOutcome.MISS_STORED
        }
    }

    /**
     * Computes a 128-bit Gradle [BuildCacheKey] using precomputed Merkle hashes from
     * Gradle's Virtual File System ([FileSystemAccess]), supporting both regular files
     * and directory trees without re-hashing file bytes on disk.
     *
     * Intentionally omits the worker/task classloader classpath hash so entries stay
     * reusable across build classpath changes as long as the inputs match.
     */
    fun computeKey(
        workerClass: Class<*>,
        scalarInputs: Map<String, String>,
        inputTrees: List<InputTreeSpec>,
        identity: String? = null,
    ): BuildCacheKey {
        val prefix = identity?.let { "[$it] " }.orEmpty()
        val hasher = Hashing.newHasher()
        hasher.putString(CACHE_KEY_VERSION)
        hasher.putString(workerClass.name)
        if (buildCacheDebugLogging) {
            LOGGER.lifecycle("{}Appending cache key version to worker cache key: {}", prefix, CACHE_KEY_VERSION)
            LOGGER.lifecycle("{}Appending implementation to worker cache key: {}", prefix, workerClass.name)
        }

        val sortedScalars = scalarInputs.toSortedMap()
        hasher.putInt(sortedScalars.size)
        for ((k, v) in sortedScalars) {
            hasher.putString(k)
            hasher.putString(v)
            if (buildCacheDebugLogging) {
                LOGGER.lifecycle("{}Appending scalar input '{}' to worker cache key: {}", prefix, k, v)
            }
        }

        val sortedInputs = inputTrees.sortedBy { it.normalizedPath }
        hasher.putInt(sortedInputs.size)
        for (input in sortedInputs) {
            val treeHash = vfs.read(input.fileOrDirectory.absolutePath).hash
            hasher.putString(input.normalizedPath)
            hasher.putHash(treeHash)
            if (buildCacheDebugLogging) {
                LOGGER.lifecycle(
                    "{}Appending input tree '{}' to worker cache key: {} ({})",
                    prefix,
                    input.normalizedPath,
                    treeHash,
                    input.fileOrDirectory.absolutePath,
                )
            }
        }
        val key = SimpleBuildCacheKey(hasher.hash())
        if (buildCacheDebugLogging) {
            LOGGER.lifecycle("{}Worker build cache key is {}", prefix, key.hashCode)
        }
        return key
    }

    private fun loadWithOrigin(
        key: BuildCacheKey,
        entity: WorkerCacheEntity,
        outputs: List<OutputTreeSpec>,
    ): OriginMetadata? {
        if (!isEnabled) return null

        vfs.invalidate(outputs.map { it.root.absolutePath })
        val result = controller.load(key, entity)
        if (!result.isPresent) return null

        val loadResult = result.get()
        // Note: gradleApi() relocates Guava's ImmutableSortedMap return type to
        // org.gradle.internal.impldep.com.google.common.collect.ImmutableSortedMap,
        // whereas runtime Gradle uses com.google.common.collect.ImmutableSortedMap.
        // Calling via Method avoids the return-type descriptor mismatch (NoSuchMethodError).
        @Suppress("UNCHECKED_CAST")
        val snapshots = RESULTING_SNAPSHOTS_METHOD.invoke(loadResult) as Map<String, FileSystemSnapshot>
        snapshots.values.forEach { snapshot ->
            snapshot.roots().forEach(vfs::record)
        }
        return loadResult.originMetadata
    }

    /** Cleans output locations prior to running a worker on a cache miss. */
    fun prepareOutputsForExecution(outputs: List<OutputTreeSpec>) {
        vfs.invalidate(outputs.map { it.root.absolutePath })
        for (spec in outputs) {
            when (spec.type) {
                TreeType.DIRECTORY -> deleter.ensureEmptyDirectory(spec.root)
                TreeType.FILE -> {
                    deleter.deleteRecursively(spec.root)
                    spec.root.parentFile?.mkdirs()
                }
            }
        }
    }

    /** Snapshots produced worker outputs into VFS and stores `tar.gz` to local + remote caches. */
    fun store(
        key: BuildCacheKey,
        entity: WorkerCacheEntity,
        outputs: List<OutputTreeSpec>,
        executionTime: Duration,
    ) {
        if (!isEnabled) return

        vfs.invalidate(outputs.map { it.root.absolutePath })
        val snapshots = LinkedHashMap<String, FileSystemSnapshot>(outputs.size)
        for (spec in outputs.sortedBy { it.name }) {
            snapshots[spec.name] = if (spec.root.exists()) {
                vfs.read(spec.root.absolutePath)
            } else {
                FileSystemSnapshot.EMPTY
            }
        }
        controller.store(key, entity, snapshots, executionTime)
    }

    private fun resolveRerunReason(currentTask: TaskInternal?): String? = when {
        rerunTasks -> RERUN_TASKS_REASON
        currentTask != null && !currentTask.outputs.upToDateSpec.isSatisfiedBy(currentTask) ->
            UP_TO_DATE_WHEN_FALSE_REASON
        else -> null
    }

    companion object {
        private val LOGGER = Logging.getLogger(WorkerCache::class.java)
        private const val CACHE_KEY_VERSION = "worker-tree-cache:v2"
        private const val RERUN_TASKS_REASON = "Executed with '--rerun-tasks'."
        private const val UP_TO_DATE_WHEN_FALSE_REASON = "Task.upToDateWhen is false."

        private val RESULTING_SNAPSHOTS_METHOD: Method =
            BuildCacheLoadResult::class.java.getMethod("getResultingSnapshots")
    }
}
