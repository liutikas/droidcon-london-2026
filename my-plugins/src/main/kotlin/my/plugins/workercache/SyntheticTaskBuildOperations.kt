package my.plugins.workercache

import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import org.gradle.api.internal.TaskInternal
import org.gradle.api.internal.tasks.SnapshotTaskInputsBuildOperationType
import org.gradle.api.internal.tasks.execution.ExecuteTaskActionBuildOperationType
import org.gradle.api.internal.tasks.execution.ExecuteTaskBuildOperationType
import org.gradle.caching.BuildCacheKey
import org.gradle.caching.internal.origin.OriginMetadata
import org.gradle.internal.execution.DefaultWorkExecutionTracker
import org.gradle.internal.execution.WorkExecutionTracker
import org.gradle.internal.hash.Hashing
import org.gradle.internal.operations.BuildOperationContext
import org.gradle.internal.operations.BuildOperationDescriptor
import org.gradle.internal.operations.BuildOperationRunner
import org.gradle.internal.operations.CallableBuildOperation
import org.gradle.internal.operations.OperationIdentifier
import org.gradle.internal.operations.RunnableBuildOperation
import org.gradle.internal.operations.trace.CustomOperationTraceSerialization

/**
 * Wraps cached units of work in synthetic Gradle build operations ([ExecuteTaskBuildOperationType],
 * [SnapshotTaskInputsBuildOperationType], and [ExecuteTaskActionBuildOperationType]) so Gradle
 * Build Scans / Develocity report per-unit cache hits (`FROM-CACHE`), avoidance savings, cache
 * keys, and pack/unpack/transfer operations.
 */
class SyntheticTaskBuildOperations(
    private val buildOperationRunner: BuildOperationRunner,
    private val workExecutionTracker: WorkExecutionTracker,
    private val buildPath: String = ":",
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

    fun <T> executeTask(
        identity: String,
        displayName: String,
        taskClass: Class<*>,
        currentTask: TaskInternal?,
        block: TaskExecutionScope.() -> T,
    ): T {
        val syntheticTaskId = NEXT_SYNTHETIC_TASK_ID.getAndDecrement()
        val enclosingTask = currentTask ?: PLACEHOLDER_TASK
        val buildScanTaskPath = deriveBuildScanTaskPath(identity, currentTask?.path)

        return buildOperationRunner.call(
            object : CallableBuildOperation<T> {
                override fun description(): BuildOperationDescriptor.Builder =
                    BuildOperationDescriptor.displayName(displayName)
                        .name(buildScanTaskPath)
                        .details(
                            SyntheticExecuteTaskDetails(
                                buildPath = buildPath,
                                taskPath = buildScanTaskPath,
                                taskId = syntheticTaskId,
                                taskClass = taskClass,
                            )
                        )

                override fun call(context: BuildOperationContext): T {
                    // Gradle's DefaultWorkExecutionTracker checks concrete ExecuteTaskBuildOperationDetails
                    // in started() but the ExecuteTaskBuildOperationType.Details interface in finished().
                    // Register this op id with the enclosing task so finished() stays balanced while
                    // Tooling API's TaskOperationMapper ignores our synthetic op.
                    buildOperationRunner.currentOperation.id?.let { opId ->
                        trackedRunningTasks?.putIfAbsent(opId, enclosingTask)
                    }
                    return TaskExecutionScope(displayName, buildScanTaskPath, context).block()
                }
            }
        )
    }

    inner class TaskExecutionScope internal constructor(
        private val displayName: String,
        private val taskPath: String,
        private val context: BuildOperationContext,
    ) {
        fun snapshotInputs(
            scalarInputs: Map<String, String>,
            outputs: List<OutputTreeSpec>,
            computeKey: () -> BuildCacheKey,
        ): BuildCacheKey = buildOperationRunner.call(
            object : CallableBuildOperation<BuildCacheKey> {
                override fun description(): BuildOperationDescriptor.Builder =
                    BuildOperationDescriptor.displayName("Snapshot inputs for $taskPath")
                        .details(SyntheticSnapshotInputsDetails)

                override fun call(snapshotContext: BuildOperationContext): BuildCacheKey {
                    val key = computeKey()
                    val valueHashes = LinkedHashMap<String, ByteArray>(scalarInputs.size)
                    for ((k, v) in scalarInputs.toSortedMap()) {
                        val hasher = Hashing.newHasher()
                        hasher.putString(v)
                        valueHashes[k] = hasher.hash().toByteArray()
                    }
                    snapshotContext.setResult(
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

        fun runAction(action: () -> Unit): Duration {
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

        fun recordBuildCacheDisabled(rerunReason: String?) {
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
        }

        fun recordCacheHit(origin: OriginMetadata) {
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
        }

        fun recordExecuted(rerunReason: String?) {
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
        }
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
    }
}
