package my.plugins.workercache

import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import org.gradle.api.internal.TaskInternal
import org.gradle.api.internal.tasks.SnapshotTaskInputsBuildOperationType
import org.gradle.api.internal.tasks.execution.ExecuteTaskActionBuildOperationType
import org.gradle.api.internal.tasks.execution.ExecuteTaskBuildOperationType
import org.gradle.api.logging.Logging
import org.gradle.caching.BuildCacheKey
import org.gradle.caching.internal.SimpleBuildCacheKey
import org.gradle.caching.internal.controller.BuildCacheController
import org.gradle.caching.internal.controller.service.BuildCacheLoadResult
import org.gradle.caching.internal.origin.OriginMetadata
import org.gradle.internal.execution.DefaultWorkExecutionTracker
import org.gradle.internal.execution.WorkExecutionTracker
import org.gradle.internal.file.Deleter
import org.gradle.internal.file.TreeType
import org.gradle.internal.hash.Hashing
import org.gradle.internal.operations.BuildOperationContext
import org.gradle.internal.operations.BuildOperationDescriptor
import org.gradle.internal.operations.BuildOperationRunner
import org.gradle.internal.operations.CallableBuildOperation
import org.gradle.internal.operations.OperationIdentifier
import org.gradle.internal.operations.RunnableBuildOperation
import org.gradle.internal.operations.trace.CustomOperationTraceSerialization
import org.gradle.internal.snapshot.FileSystemSnapshot
import org.gradle.internal.vfs.FileSystemAccess

class WorkerCache(
    private val controller: BuildCacheController,
    private val vfs: FileSystemAccess,
    private val deleter: Deleter,
    private val buildOperationRunner: BuildOperationRunner,
    private val workExecutionTracker: WorkExecutionTracker,
    private val buildPath: String = ":",
    private val buildCacheEnabled: Boolean = controller.isEnabled,
    private val rerunTasks: Boolean = false,
    private val buildCacheDebugLogging: Boolean = false,
) {
    private val trackedRunningTasks: MutableMap<OperationIdentifier, TaskInternal>? by lazy {
        val tracker = workExecutionTracker as? DefaultWorkExecutionTracker ?: return@lazy null
        val listenerField = DefaultWorkExecutionTracker::class.java
            .getDeclaredField("operationListener")
            .apply { isAccessible = true }
        val listener = listenerField.get(tracker)
        val runningField = listener.javaClass
            .getDeclaredField("runningTasks")
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        runningField.get(listener) as MutableMap<OperationIdentifier, TaskInternal>
    }

    val isEnabled: Boolean
        get() = buildCacheEnabled && controller.isEnabled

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

    /**
     * Executes a unit of computation backed by Gradle's local + remote build cache, wrapped in a
     * synthetic [ExecuteTaskBuildOperationType] operation so Gradle Build Scans / Develocity report
     * per-unit cache hits (`FROM-CACHE`), avoidance savings, keys, and pack/unpack/transfer ops.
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
        val syntheticTaskId = NEXT_SYNTHETIC_TASK_ID.getAndDecrement()
        val currentTask = workExecutionTracker.currentTask.orElse(null)
        val enclosingTask = currentTask ?: PLACEHOLDER_TASK
        val buildScanTaskPath = deriveBuildScanTaskPath(identity, currentTask?.path)

        return buildOperationRunner.call(
            object : CallableBuildOperation<WorkerCacheOutcome> {
                override fun description(): BuildOperationDescriptor.Builder =
                    BuildOperationDescriptor.displayName(displayName)
                        .name(buildScanTaskPath)
                        .details(
                            SyntheticExecuteTaskDetails(
                                buildPath = buildPath,
                                taskPath = buildScanTaskPath,
                                taskId = syntheticTaskId,
                                taskClass = workerClass,
                            )
                        )

                override fun call(context: BuildOperationContext): WorkerCacheOutcome {
                    // Gradle's DefaultWorkExecutionTracker checks concrete ExecuteTaskBuildOperationDetails
                    // in started() but the ExecuteTaskBuildOperationType.Details interface in finished().
                    // Register this op id with the enclosing task so finished() stays balanced while
                    // Tooling API's TaskOperationMapper ignores our synthetic op.
                    buildOperationRunner.currentOperation.id?.let { opId ->
                        trackedRunningTasks?.putIfAbsent(opId, enclosingTask)
                    }

                    val cacheEnabled = isEnabled
                    val rerunReason = resolveRerunReason(currentTask)

                    if (!cacheEnabled) {
                        if (buildCacheDebugLogging) {
                            LOGGER.lifecycle(
                                "[{}] Worker build cache disabled (skipping lookup and store)",
                                identity,
                            )
                        }
                        executeAction(displayName, outputs, action)
                        context.setResult(
                            SyntheticExecuteTaskResult(
                                skipMessage = null,
                                skipReasonMessage = null,
                                originBuildInvocationId = null,
                                originBuildCacheKeyBytes = null,
                                originExecutionTime = null,
                                cachingDisabledReasonCategory = "BUILD_CACHE_DISABLED",
                                cachingDisabledReasonMessage = "Build cache is disabled",
                                upToDateMessages = listOfNotNull(rerunReason),
                            )
                        )
                        return WorkerCacheOutcome.MISS_UNCACHED
                    }

                    val key = snapshotAndComputeKey(
                        identity = identity,
                        taskPath = buildScanTaskPath,
                        workerClass = workerClass,
                        scalarInputs = scalarInputs,
                        inputTrees = inputTrees,
                        outputs = outputs,
                    )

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
                            context.setResult(
                                SyntheticExecuteTaskResult(
                                    skipMessage = "FROM-CACHE",
                                    skipReasonMessage = "Loaded from worker build cache",
                                    originBuildInvocationId = origin.buildInvocationId,
                                    originBuildCacheKeyBytes = origin.buildCacheKey.toByteArray(),
                                    originExecutionTime = origin.executionTime.toMillis(),
                                    cachingDisabledReasonCategory = null,
                                    cachingDisabledReasonMessage = null,
                                    upToDateMessages = emptyList(),
                                )
                            )
                            return WorkerCacheOutcome.HIT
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

                    val elapsed = executeAction(displayName, outputs, action)
                    store(key, entity, outputs, elapsed)
                    if (buildCacheDebugLogging) {
                        LOGGER.lifecycle(
                            "[{}] Worker build cache stored entry for key {}",
                            identity,
                            key.hashCode,
                        )
                    }
                    context.setResult(
                        SyntheticExecuteTaskResult(
                            skipMessage = null,
                            skipReasonMessage = null,
                            originBuildInvocationId = null,
                            originBuildCacheKeyBytes = null,
                            originExecutionTime = null,
                            cachingDisabledReasonCategory = null,
                            cachingDisabledReasonMessage = null,
                            upToDateMessages = listOf(
                                rerunReason ?: "Cache entry was not found in the build cache",
                            ),
                        )
                    )
                    return WorkerCacheOutcome.MISS_STORED
                }
            }
        )
    }

    private fun executeAction(
        displayName: String,
        outputs: List<OutputTreeSpec>,
        action: () -> Unit,
    ): Duration {
        prepareOutputsForExecution(outputs)
        val startNanos = System.nanoTime()
        buildOperationRunner.run(
            object : RunnableBuildOperation {
                override fun description(): BuildOperationDescriptor.Builder =
                    BuildOperationDescriptor.displayName("Execute $displayName")
                        .details(SyntheticTaskActionDetails)

                override fun run(actionContext: BuildOperationContext) {
                    action()
                    actionContext.setResult(SyntheticTaskActionResult)
                }
            }
        )
        return Duration.ofNanos(System.nanoTime() - startNanos)
    }

    private fun resolveRerunReason(currentTask: TaskInternal?): String? = when {
        rerunTasks -> RERUN_TASKS_REASON
        currentTask != null && !currentTask.outputs.upToDateSpec.isSatisfiedBy(currentTask) ->
            UP_TO_DATE_WHEN_FALSE_REASON
        else -> null
    }

    private fun deriveBuildScanTaskPath(identity: String, enclosingTaskPath: String?): String {
        if (enclosingTaskPath == null || identity == enclosingTaskPath) {
            return identity
        }
        val suffix = identity
            .removePrefix("$enclosingTaskPath:")
            .trimStart(':')
            .replace(':', '-')
        return if (suffix.isEmpty()) enclosingTaskPath else "$enclosingTaskPath[$suffix]"
    }

    private fun snapshotAndComputeKey(
        identity: String,
        taskPath: String,
        workerClass: Class<*>,
        scalarInputs: Map<String, String>,
        inputTrees: List<InputTreeSpec>,
        outputs: List<OutputTreeSpec>,
    ): BuildCacheKey = buildOperationRunner.call(
        object : CallableBuildOperation<BuildCacheKey> {
            override fun description(): BuildOperationDescriptor.Builder =
                BuildOperationDescriptor.displayName("Snapshot inputs for $taskPath")
                    .details(SyntheticSnapshotInputsDetails)

            override fun call(context: BuildOperationContext): BuildCacheKey {
                val key = computeKey(workerClass, scalarInputs, inputTrees, identity = identity)
                val valueHashes = LinkedHashMap<String, ByteArray>(scalarInputs.size)
                for ((k, v) in scalarInputs.toSortedMap()) {
                    val hasher = Hashing.newHasher()
                    hasher.putString(v)
                    valueHashes[k] = hasher.hash().toByteArray()
                }
                context.setResult(
                    SyntheticSnapshotInputsResult(
                        hashBytes = key.toByteArray(),
                        inputValueHashes = valueHashes,
                        outputNames = outputs.map { it.name }.sorted(),
                    )
                )
                return key
            }
        }
    )

    private class SyntheticExecuteTaskDetails(
        private val buildPath: String,
        private val taskPath: String,
        private val taskId: Long,
        private val taskClass: Class<*>,
    ) : ExecuteTaskBuildOperationType.Details, CustomOperationTraceSerialization {
        override fun getBuildPath(): String = buildPath
        override fun getTaskPath(): String = taskPath
        override fun getTaskId(): Long = taskId
        override fun getTaskClass(): Class<*> = taskClass
        override fun getCustomOperationTraceSerializableModel(): Any = mapOf(
            "buildPath" to buildPath,
            "taskPath" to taskPath,
            "taskClass" to taskClass.name,
            "taskId" to taskId,
        )
    }

    private class SyntheticExecuteTaskResult(
        private val skipMessage: String?,
        private val skipReasonMessage: String?,
        private val originBuildInvocationId: String?,
        private val originBuildCacheKeyBytes: ByteArray?,
        private val originExecutionTime: Long?,
        private val cachingDisabledReasonCategory: String?,
        private val cachingDisabledReasonMessage: String?,
        private val upToDateMessages: List<String>,
    ) : ExecuteTaskBuildOperationType.Result {
        override fun getSkipMessage(): String? = skipMessage
        override fun getSkipReasonMessage(): String? = skipReasonMessage
        override fun isActionable(): Boolean = true
        override fun getOriginBuildInvocationId(): String? = originBuildInvocationId
        override fun getOriginBuildCacheKeyBytes(): ByteArray? = originBuildCacheKeyBytes
        override fun getOriginExecutionTime(): Long? = originExecutionTime
        override fun getCachingDisabledReasonMessage(): String? = cachingDisabledReasonMessage
        override fun getCachingDisabledReasonCategory(): String? = cachingDisabledReasonCategory
        override fun getUpToDateMessages(): List<String> = upToDateMessages
        override fun isIncremental(): Boolean = false
    }

    private object SyntheticSnapshotInputsDetails : SnapshotTaskInputsBuildOperationType.Details

    private class SyntheticSnapshotInputsResult(
        private val hashBytes: ByteArray,
        private val inputValueHashes: Map<String, ByteArray>,
        private val outputNames: List<String>,
    ) : SnapshotTaskInputsBuildOperationType.Result {
        override fun getHashBytes(): ByteArray = hashBytes
        override fun getClassLoaderHashBytes(): ByteArray? = null
        override fun getActionClassLoaderHashesBytes(): List<ByteArray> = emptyList()
        override fun getActionClassNames(): List<String> = emptyList()
        override fun getInputValueHashesBytes(): Map<String, ByteArray> = inputValueHashes
        override fun visitInputFileProperties(
            visitor: SnapshotTaskInputsBuildOperationType.Result.InputFilePropertyVisitor,
        ) = Unit

        @Suppress("OVERRIDE_DEPRECATION")
        override fun getInputPropertiesLoadedByUnknownClassLoader(): Set<String>? = null
        override fun getOutputPropertyNames(): List<String> = outputNames
    }

    private object SyntheticTaskActionDetails : ExecuteTaskActionBuildOperationType.Details

    private object SyntheticTaskActionResult : ExecuteTaskActionBuildOperationType.Result

    companion object {
        private val LOGGER = Logging.getLogger(WorkerCache::class.java)
        private const val CACHE_KEY_VERSION = "worker-tree-cache:v2"
        private const val RERUN_TASKS_REASON = "Executed with '--rerun-tasks'."
        private const val UP_TO_DATE_WHEN_FALSE_REASON = "Task.upToDateWhen is false."

        private val NEXT_SYNTHETIC_TASK_ID = AtomicLong(-1L)

        private val PLACEHOLDER_TASK: TaskInternal = Proxy.newProxyInstance(
            TaskInternal::class.java.classLoader,
            arrayOf(TaskInternal::class.java),
        ) { proxy, method, _ ->
            when (method.name) {
                "toString" -> "WorkerCachePlaceholderTask"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> false
                else -> throw UnsupportedOperationException("Unexpected call to ${method.name}")
            }
        } as TaskInternal

        private val RESULTING_SNAPSHOTS_METHOD: Method =
            BuildCacheLoadResult::class.java.getMethod("getResultingSnapshots")
    }
}
