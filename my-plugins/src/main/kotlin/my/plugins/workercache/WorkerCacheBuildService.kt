package my.plugins.workercache

import javax.inject.Inject
import org.gradle.StartParameter
import org.gradle.api.invocation.Gradle
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.services.BuildServiceRegistry
import org.gradle.api.services.internal.DefaultBuildServicesRegistry
import org.gradle.caching.internal.controller.BuildCacheController
import org.gradle.internal.build.BuildState
import org.gradle.internal.execution.WorkExecutionTracker
import org.gradle.internal.file.Deleter
import org.gradle.internal.operations.BuildOperationRunner
import org.gradle.internal.service.ServiceRegistry
import org.gradle.internal.vfs.FileSystemAccess

abstract class WorkerCacheBuildService : BuildService<BuildServiceParameters.None> {

    @get:Inject
    protected abstract val buildServiceRegistry: BuildServiceRegistry

    val workerCache: WorkerCache by lazy {
        val servicesField = DefaultBuildServicesRegistry::class.java
            .getDeclaredField("services")
            .apply { isAccessible = true }
        val buildScopeServices = servicesField.get(buildServiceRegistry) as ServiceRegistry

        val startParameter = buildScopeServices.get(StartParameter::class.java)
        val workExecutionTracker = buildScopeServices.get(WorkExecutionTracker::class.java)

        WorkerCache(
            controller = buildScopeServices.get(BuildCacheController::class.java),
            vfs = buildScopeServices.get(FileSystemAccess::class.java),
            deleter = buildScopeServices.get(Deleter::class.java),
            workExecutionTracker = workExecutionTracker,
            buildScanOperations = SyntheticTaskBuildOperations(
                buildOperationRunner = buildScopeServices.get(BuildOperationRunner::class.java),
                workExecutionTracker = workExecutionTracker,
                buildPath = buildScopeServices.get(BuildState::class.java).identityPath.asString(),
            ),
            buildCacheEnabled = startParameter.isBuildCacheEnabled,
            rerunTasks = startParameter.isRerunTasks,
            buildCacheDebugLogging = startParameter.isBuildCacheDebugLogging,
        )
    }

    companion object {
        const val NAME = "workerTreeCache"

        fun registerIfAbsent(gradle: Gradle): Provider<WorkerCacheBuildService> =
            gradle.sharedServices.registerIfAbsent(NAME, WorkerCacheBuildService::class.java) {}
    }
}
