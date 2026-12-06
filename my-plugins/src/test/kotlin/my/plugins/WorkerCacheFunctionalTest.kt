package my.plugins

import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.io.TempDir

class WorkerCacheFunctionalTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `hits worker cache when build plugin classpath changes`() {
        val projectDir = tempDir.resolve("classpath-project").apply { mkdirs() }
        val localCacheDir = tempDir.resolve("classpath-local-cache").apply { mkdirs() }

        writeGradleProperties(projectDir)
        projectDir.resolve("settings.gradle.kts").writeText(
            settingsWithLocalCache("test-classpath-change", localCacheDir)
        )
        projectDir.resolve("build.gradle.kts").writeText(javaLibraryPluginBuild())
        writeJavaGreeter(projectDir, version = 1)

        val baseClasspath = GradleRunner.create().withPluginClasspath().pluginClasspath

        val run1 = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath(baseClasspath)
            .withArguments("generateApi")
            .build()
        assertEquals(TaskOutcome.SUCCESS, run1.task(":generateApi")?.outcome, run1.output)
        assertTrue(
            run1.output.contains("Metalava completed: MISS_STORED"),
            run1.output,
        )
        val expectedApi = projectDir.resolve("api/current.txt").readText()

        // Repackage the plugin jar with an extra entry and append an extra jar to change the
        // classloader hash. Pass --no-configuration-cache so Gradle re-evaluates the task against
        // the new plugin classpath instead of reusing the prior configuration cache entry.
        val modifiedClasspath = baseClasspath.map { entry ->
            if (entry.isFile && entry.extension == "jar" && entry.name.startsWith("my-plugins")) {
                val repacked = tempDir.resolve("my-plugins-modified.jar")
                JarFile(entry).use { src ->
                    JarOutputStream(repacked.outputStream()).use { dst ->
                        src.entries().asSequence().forEach { srcEntry ->
                            dst.putNextEntry(JarEntry(srcEntry.name))
                            if (!srcEntry.isDirectory) {
                                src.getInputStream(srcEntry).use { it.copyTo(dst) }
                            }
                            dst.closeEntry()
                        }
                        dst.putNextEntry(JarEntry("classpath-change-marker.txt"))
                        dst.write("changed-classpath".toByteArray())
                        dst.closeEntry()
                    }
                }
                repacked
            } else {
                entry
            }
        }
        val extraJar = tempDir.resolve("extra-classpath-change.jar")
        JarOutputStream(extraJar.outputStream()).use { jar ->
            jar.putNextEntry(JarEntry("marker.txt"))
            jar.write("changed-classpath".toByteArray())
            jar.closeEntry()
        }
        assertTrue(projectDir.resolve("api").deleteRecursively())

        val run2 = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath(modifiedClasspath + extraJar)
            .withArguments("generateApi", "--no-configuration-cache")
            .build()
        assertEquals(TaskOutcome.SUCCESS, run2.task(":generateApi")?.outcome, run2.output)
        assertTrue(
            run2.output.contains("Metalava completed: HIT"),
            run2.output,
        )
        assertEquals(expectedApi, projectDir.resolve("api/current.txt").readText())
    }

    @Test
    fun `emits synthetic task build operations for build scan reporting`() {
        val projectDir = tempDir.resolve("ops-project").apply { mkdirs() }
        val localCacheDir = tempDir.resolve("ops-local-cache").apply { mkdirs() }
        val logFile = projectDir.resolve("build-ops.log")

        writeGradleProperties(projectDir)
        projectDir.resolve("settings.gradle.kts").writeText(
            settingsWithLocalCache("test-build-ops", localCacheDir)
        )
        projectDir.resolve("build.gradle.kts").writeText(javaLibraryPluginBuild())
        writeJavaGreeter(projectDir, version = 1)

        val initScript = tempDir.resolve("record-build-ops.init.gradle.kts")
        initScript.writeText(
            """
            import java.io.File
            import java.util.concurrent.ConcurrentHashMap
            import org.gradle.api.internal.GradleInternal
            import org.gradle.api.internal.tasks.SnapshotTaskInputsBuildOperationType
            import org.gradle.api.internal.tasks.execution.ExecuteTaskBuildOperationType
            import org.gradle.caching.internal.operations.BuildCacheArchivePackBuildOperationType
            import org.gradle.caching.internal.operations.BuildCacheArchiveUnpackBuildOperationType
            import org.gradle.caching.internal.operations.BuildCacheLocalLoadBuildOperationType
            import org.gradle.caching.internal.operations.BuildCacheLocalStoreBuildOperationType
            import org.gradle.internal.operations.notify.BuildOperationFinishedNotification
            import org.gradle.internal.operations.notify.BuildOperationNotificationListener
            import org.gradle.internal.operations.notify.BuildOperationNotificationListenerRegistrar
            import org.gradle.internal.operations.notify.BuildOperationProgressNotification
            import org.gradle.internal.operations.notify.BuildOperationStartedNotification

            val registrar = (gradle as GradleInternal).services.get(
                BuildOperationNotificationListenerRegistrar::class.java
            )
            val parents = ConcurrentHashMap<Any, Any>()
            val taskPaths = ConcurrentHashMap<Any, String>()
            val lines = java.util.Collections.synchronizedList(mutableListOf<String>())
            val outFile = File("${logFile.invariantSeparatorsPath}")

            fun nearestTask(opId: Any?): String {
                var cursor = opId
                while (cursor != null) {
                    val path = taskPaths[cursor]
                    if (path != null) return path
                    cursor = parents[cursor]
                }
                return "NONE"
            }

            registrar.register(object : BuildOperationNotificationListener {
                override fun started(n: BuildOperationStartedNotification) {
                    val id = n.notificationOperationId
                    n.notificationOperationParentId?.let { parents[id] = it }
                    val details = n.notificationOperationDetails
                    if (details is ExecuteTaskBuildOperationType.Details) {
                        taskPaths[id] = details.taskPath
                        lines.add("TASK_START path=${'$'}{details.taskPath} buildPath=${'$'}{details.buildPath} taskId=${'$'}{details.taskId} class=${'$'}{details.taskClass.simpleName}")
                    }
                }

                override fun progress(n: BuildOperationProgressNotification) = Unit

                override fun finished(n: BuildOperationFinishedNotification) {
                    val id = n.notificationOperationId
                    val details = n.notificationOperationDetails
                    val result = n.notificationOperationResult
                    when (details) {
                        is ExecuteTaskBuildOperationType.Details -> {
                            val r = result as? ExecuteTaskBuildOperationType.Result
                            lines.add(
                                "TASK_END path=${'$'}{details.taskPath} skip=${'$'}{r?.skipMessage} " +
                                    "disabledCat=${'$'}{r?.cachingDisabledReasonCategory} " +
                                    "hasOriginId=${'$'}{r?.originBuildInvocationId != null} " +
                                    "originKeyLen=${'$'}{r?.originBuildCacheKeyBytes?.size} " +
                                    "hasOriginTime=${'$'}{r?.originExecutionTime != null} " +
                                    "upToDate=${'$'}{r?.upToDateMessages}"
                            )
                        }
                        is SnapshotTaskInputsBuildOperationType.Details -> {
                            val r = result as? SnapshotTaskInputsBuildOperationType.Result
                            val owner = nearestTask(n.notificationOperationParentId)
                            if (owner.contains("[")) {
                                lines.add("SNAPSHOT owner=${'$'}owner keyLen=${'$'}{r?.hashBytes?.size} outputs=${'$'}{r?.outputPropertyNames}")
                            }
                        }
                        is BuildCacheLocalLoadBuildOperationType.Details -> {
                            val r = result as? BuildCacheLocalLoadBuildOperationType.Result
                            val owner = nearestTask(n.notificationOperationParentId)
                            lines.add("LOCAL_LOAD owner=${'$'}owner hit=${'$'}{r?.isHit} key=${'$'}{details.cacheKey}")
                        }
                        is BuildCacheLocalStoreBuildOperationType.Details -> {
                            val owner = nearestTask(n.notificationOperationParentId)
                            lines.add("LOCAL_STORE owner=${'$'}owner key=${'$'}{details.cacheKey}")
                        }
                        is BuildCacheArchivePackBuildOperationType.Details -> {
                            val owner = nearestTask(n.notificationOperationParentId)
                            lines.add("PACK owner=${'$'}owner key=${'$'}{details.cacheKey}")
                        }
                        is BuildCacheArchiveUnpackBuildOperationType.Details -> {
                            val owner = nearestTask(n.notificationOperationParentId)
                            lines.add("UNPACK owner=${'$'}owner key=${'$'}{details.cacheKey}")
                        }
                    }
                    synchronized(lines) {
                        outFile.writeText(lines.joinToString("\n"))
                    }
                }
            })
            """.trimIndent()
        )

        fun runWithInitScript(vararg extraArgs: String) = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(
                listOf("generateApi") + extraArgs + listOf(
                    "--no-configuration-cache",
                    "--init-script",
                    initScript.absolutePath,
                )
            )
            .build()

        // 1. Cold build: synthetic task reports miss + pack + local store attached to :generateApi[metalava].
        runWithInitScript()
        val log1 = logFile.readText()
        assertTrue(log1.contains("TASK_START path=:generateApi[metalava] buildPath=: "), log1)
        assertTrue(log1.contains("class=MetalavaTask"), log1)
        assertTrue(log1.contains("SNAPSHOT owner=:generateApi[metalava] keyLen=16 outputs=[outputFile]"), log1)
        assertTrue(log1.contains("LOCAL_LOAD owner=:generateApi[metalava] hit=false"), log1)
        assertTrue(log1.contains("PACK owner=:generateApi[metalava]"), log1)
        assertTrue(log1.contains("LOCAL_STORE owner=:generateApi[metalava]"), log1)
        assertTrue(
            log1.contains("TASK_END path=:generateApi[metalava] skip=null disabledCat=null hasOriginId=false"),
            log1,
        )

        // 2. Delete output -> hits FROM-CACHE with origin metadata + unpack.
        assertTrue(projectDir.resolve("api").deleteRecursively())
        logFile.delete()
        runWithInitScript()
        val log2 = logFile.readText()
        assertTrue(log2.contains("LOCAL_LOAD owner=:generateApi[metalava] hit=true"), log2)
        assertTrue(log2.contains("UNPACK owner=:generateApi[metalava]"), log2)
        assertTrue(
            log2.contains(
                "TASK_END path=:generateApi[metalava] skip=FROM-CACHE disabledCat=null " +
                    "hasOriginId=true originKeyLen=16 hasOriginTime=true"
            ),
            log2,
        )

        // 3. --rerun-tasks: skips LOCAL_LOAD, still packs + stores, reports rerun-tasks reason.
        logFile.delete()
        runWithInitScript("--rerun-tasks")
        val log3 = logFile.readText()
        assertFalse(log3.contains("LOCAL_LOAD owner=:generateApi[metalava]"), log3)
        assertTrue(log3.contains("PACK owner=:generateApi[metalava]"), log3)
        assertTrue(log3.contains("LOCAL_STORE owner=:generateApi[metalava]"), log3)
        assertTrue(
            log3.contains(
                "TASK_END path=:generateApi[metalava] skip=null disabledCat=null " +
                    "hasOriginId=false originKeyLen=null hasOriginTime=false " +
                    "upToDate=[Executed with '--rerun-tasks'.]"
            ),
            log3,
        )

        // 4. --rerun: skips LOCAL_LOAD, still packs + stores, reports upToDateWhen false reason.
        logFile.delete()
        runWithInitScript("--rerun")
        val log4 = logFile.readText()
        assertFalse(log4.contains("LOCAL_LOAD owner=:generateApi[metalava]"), log4)
        assertTrue(log4.contains("PACK owner=:generateApi[metalava]"), log4)
        assertTrue(log4.contains("LOCAL_STORE owner=:generateApi[metalava]"), log4)
        assertTrue(
            log4.contains(
                "TASK_END path=:generateApi[metalava] skip=null disabledCat=null " +
                    "hasOriginId=false originKeyLen=null hasOriginTime=false " +
                    "upToDate=[Task.upToDateWhen is false.]"
            ),
            log4,
        )

        // 5. --no-build-cache: skips SNAPSHOT, LOCAL_LOAD, PACK, and LOCAL_STORE; reports BUILD_CACHE_DISABLED.
        assertTrue(projectDir.resolve("api").deleteRecursively())
        logFile.delete()
        runWithInitScript("--no-build-cache")
        val log5 = logFile.readText()
        assertFalse(log5.contains("SNAPSHOT owner=:generateApi[metalava]"), log5)
        assertFalse(log5.contains("LOCAL_LOAD owner=:generateApi[metalava]"), log5)
        assertFalse(log5.contains("PACK owner=:generateApi[metalava]"), log5)
        assertFalse(log5.contains("LOCAL_STORE owner=:generateApi[metalava]"), log5)
        assertTrue(
            log5.contains(
                "TASK_END path=:generateApi[metalava] skip=null disabledCat=BUILD_CACHE_DISABLED " +
                    "hasOriginId=false originKeyLen=null hasOriginTime=false upToDate=[]"
            ),
            log5,
        )
    }

    @Test
    fun `respects --rerun, --rerun-tasks, and --no-build-cache with configuration cache`() {
        val projectDir = tempDir.resolve("flags-project").apply { mkdirs() }
        val localCacheDir = tempDir.resolve("flags-local-cache").apply { mkdirs() }

        writeGradleProperties(projectDir)
        projectDir.resolve("settings.gradle.kts").writeText(
            settingsWithLocalCache(
                projectName = "test-worker-cache-flags",
                localCacheDir = localCacheDir,
                includes = listOf(":a", ":b"),
            )
        )
        val projectADir = projectDir.resolve("a").apply { mkdirs() }
        val projectBDir = projectDir.resolve("b").apply { mkdirs() }
        projectADir.resolve("build.gradle.kts").writeText(javaLibraryPluginBuild())
        projectBDir.resolve("build.gradle.kts").writeText(javaLibraryPluginBuild())
        writeJavaGreeter(projectADir, className = "GreeterA", version = 1)
        writeJavaGreeter(projectBDir, className = "GreeterB", version = 1)

        fun runGradle(vararg args: String) = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(*args)
            .build()

        val cacheKeyPattern = Regex("[0-9a-f]{32}")
        fun localCacheEntryFiles(): List<File> =
            localCacheDir.listFiles().orEmpty().filter { it.isFile && cacheKeyPattern.matches(it.name) }

        fun localCacheContains(needle: String): Boolean =
            localCacheEntryFiles().any { file ->
                val text = GZIPInputStream(file.inputStream()).use { it.readBytes().decodeToString() }
                text.contains(needle) || text.contains(needle.replace(":", "\\:"))
            }

        fun wipeLocalCache() {
            assertTrue(localCacheDir.deleteRecursively())
            localCacheDir.mkdirs()
        }

        // 1. Cold build populates local cache + stores configuration cache.
        val cold = runGradle(":a:generateApi", ":b:generateApi")
        assertEquals(TaskOutcome.SUCCESS, cold.task(":a:generateApi")?.outcome, cold.output)
        assertEquals(TaskOutcome.SUCCESS, cold.task(":b:generateApi")?.outcome, cold.output)
        assertTrue(
            cold.output.contains("[:a:generateApi] Metalava completed: MISS_STORED"),
            cold.output,
        )
        assertTrue(
            cold.output.contains("[:b:generateApi] Metalava completed: MISS_STORED"),
            cold.output,
        )

        // 2. --rerun-tasks reuses configuration cache, bypasses warm worker caches for all tasks, and still stores.
        val rerunTasksWarm = runGradle(":a:generateApi", ":b:generateApi", "--rerun-tasks")
        assertTrue(rerunTasksWarm.output.contains("Reusing configuration cache."), rerunTasksWarm.output)
        assertEquals(TaskOutcome.SUCCESS, rerunTasksWarm.task(":a:generateApi")?.outcome, rerunTasksWarm.output)
        assertEquals(TaskOutcome.SUCCESS, rerunTasksWarm.task(":b:generateApi")?.outcome, rerunTasksWarm.output)
        assertTrue(
            rerunTasksWarm.output.contains("[:a:generateApi] Metalava completed: MISS_STORED"),
            rerunTasksWarm.output,
        )
        assertTrue(
            rerunTasksWarm.output.contains("[:b:generateApi] Metalava completed: MISS_STORED"),
            rerunTasksWarm.output,
        )

        wipeLocalCache()
        val rerunTasksPopulate = runGradle(":a:generateApi", ":b:generateApi", "--rerun-tasks")
        assertTrue(rerunTasksPopulate.output.contains("Reusing configuration cache."), rerunTasksPopulate.output)
        assertTrue(
            localCacheContains(":a:generateApi:metalava"),
            "Expected --rerun-tasks to still store worker cache entries when build cache is enabled",
        )

        // 3. --no-build-cache reuses configuration cache, bypasses warm worker caches, and does NOT store.
        assertTrue(projectADir.resolve("api").deleteRecursively())
        assertTrue(projectBDir.resolve("api").deleteRecursively())
        val noCacheWarm = runGradle(":a:generateApi", ":b:generateApi", "--no-build-cache")
        assertTrue(noCacheWarm.output.contains("Reusing configuration cache."), noCacheWarm.output)
        assertEquals(TaskOutcome.SUCCESS, noCacheWarm.task(":a:generateApi")?.outcome, noCacheWarm.output)
        assertTrue(
            noCacheWarm.output.contains("[:a:generateApi] Metalava completed: MISS_UNCACHED"),
            noCacheWarm.output,
        )

        wipeLocalCache()
        assertTrue(projectADir.resolve("api").deleteRecursively())
        assertTrue(projectBDir.resolve("api").deleteRecursively())
        val noCacheEmpty = runGradle(":a:generateApi", ":b:generateApi", "--no-build-cache")
        assertTrue(noCacheEmpty.output.contains("Reusing configuration cache."), noCacheEmpty.output)
        assertTrue(
            localCacheEntryFiles().isEmpty(),
            "Expected --no-build-cache not to store any build cache entries",
        )

        // 4. Repopulate caches, then verify per-task --rerun skips load ONLY for :a:generateApi while
        //    :b:generateApi still hits its worker cache.
        assertTrue(projectADir.resolve("api").deleteRecursively())
        assertTrue(projectBDir.resolve("api").deleteRecursively())
        runGradle(":a:generateApi", ":b:generateApi")

        assertTrue(projectBDir.resolve("api").deleteRecursively())
        val scopedRerun = runGradle(":a:generateApi", "--rerun", ":b:generateApi")
        assertEquals(TaskOutcome.SUCCESS, scopedRerun.task(":a:generateApi")?.outcome, scopedRerun.output)
        assertEquals(TaskOutcome.SUCCESS, scopedRerun.task(":b:generateApi")?.outcome, scopedRerun.output)
        assertTrue(
            scopedRerun.output.contains("[:a:generateApi] Metalava completed: MISS_STORED"),
            scopedRerun.output,
        )
        assertTrue(
            scopedRerun.output.contains("[:b:generateApi] Metalava completed: HIT"),
            scopedRerun.output,
        )

        // 5. Re-running with --rerun reuses its configuration cache entry, still bypasses cache load, and stores.
        wipeLocalCache()
        val rerun1 = runGradle(":a:generateApi", "--rerun")
        assertTrue(
            rerun1.output.contains("[:a:generateApi] Metalava completed: MISS_STORED"),
            rerun1.output,
        )
        assertTrue(
            localCacheContains(":a:generateApi:metalava"),
            "Expected --rerun to store fresh worker cache entries when build cache is enabled",
        )

        val rerun2 = runGradle(":a:generateApi", "--rerun")
        assertTrue(rerun2.output.contains("Reusing configuration cache."), rerun2.output)
        assertTrue(
            rerun2.output.contains("[:a:generateApi] Metalava completed: MISS_STORED"),
            rerun2.output,
        )
    }

    @Test
    fun `logs hash calculation and cache hit status when org gradle caching debug is enabled`() {
        val projectDir = tempDir.resolve("debug-log-project").apply { mkdirs() }
        val localCacheDir = tempDir.resolve("debug-log-cache").apply { mkdirs() }

        writeGradleProperties(projectDir)
        projectDir.resolve("settings.gradle.kts").writeText(
            settingsWithLocalCache("test-debug-logging", localCacheDir)
        )
        projectDir.resolve("build.gradle.kts").writeText(javaLibraryPluginBuild())
        writeJavaGreeter(projectDir, version = 1)

        fun runGradle(vararg args: String) = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(*args)
            .build()

        // 1. Default run without -Dorg.gradle.caching.debug=true stays quiet on hash calculation / hit details.
        val quietRun = runGradle("generateApi")
        assertEquals(TaskOutcome.SUCCESS, quietRun.task(":generateApi")?.outcome, quietRun.output)
        assertFalse(quietRun.output.contains("Appending implementation to worker cache key"), quietRun.output)
        assertFalse(quietRun.output.contains("Worker build cache key is"), quietRun.output)
        assertFalse(quietRun.output.contains("Worker build cache HIT"), quietRun.output)
        assertFalse(quietRun.output.contains("Worker build cache MISS"), quietRun.output)

        // 2. Delete output and enable -Dorg.gradle.caching.debug=true -> reuses CC, logs hash inputs + key + HIT.
        assertTrue(projectDir.resolve("api").deleteRecursively())
        val hitDebugRun = runGradle("generateApi", "-Dorg.gradle.caching.debug=true")
        assertEquals(TaskOutcome.SUCCESS, hitDebugRun.task(":generateApi")?.outcome, hitDebugRun.output)
        assertTrue(hitDebugRun.output.contains("Reusing configuration cache."), hitDebugRun.output)

        val keyPattern = Regex("""\[:generateApi:metalava] Worker build cache key is ([0-9a-f]{32})""")
        val keyV1Match = keyPattern.find(hitDebugRun.output)
        assertTrue(keyV1Match != null, hitDebugRun.output)
        val keyV1 = keyV1Match.groupValues[1]

        assertTrue(
            hitDebugRun.output.contains(
                "[:generateApi:metalava] Appending cache key version to worker cache key: worker-tree-cache:v2"
            ),
            hitDebugRun.output,
        )
        assertTrue(
            hitDebugRun.output.contains(
                "[:generateApi:metalava] Appending implementation to worker cache key: my.plugins.MetalavaTask"
            ),
            hitDebugRun.output,
        )
        assertTrue(
            hitDebugRun.output.contains(
                "[:generateApi:metalava] Appending scalar input 'signatureFormat' to worker cache key: 4.0"
            ),
            hitDebugRun.output,
        )
        assertTrue(
            hitDebugRun.output.contains(
                "[:generateApi:metalava] Appending scalar input 'useJdkHome' to worker cache key: true"
            ),
            hitDebugRun.output,
        )
        assertTrue(
            hitDebugRun.output.contains(
                "[:generateApi:metalava] Appending input tree 'source/src/main/java' to worker cache key:"
            ),
            hitDebugRun.output,
        )
        assertTrue(
            hitDebugRun.output.contains(
                "[:generateApi:metalava] Worker build cache HIT for key $keyV1 (origin build:"
            ),
            hitDebugRun.output,
        )

        // 3. Edit source and run with -Dorg.gradle.caching.debug=true -> new cache key, logs MISS + stored.
        writeJavaGreeter(projectDir, version = 2)
        val missDebugRun = runGradle("generateApi", "-Dorg.gradle.caching.debug=true")
        assertEquals(TaskOutcome.SUCCESS, missDebugRun.task(":generateApi")?.outcome, missDebugRun.output)
        assertTrue(missDebugRun.output.contains("Reusing configuration cache."), missDebugRun.output)

        val keyV2Match = keyPattern.find(missDebugRun.output)
        assertTrue(keyV2Match != null, missDebugRun.output)
        val keyV2 = keyV2Match.groupValues[1]
        assertNotEquals(keyV1, keyV2)

        assertTrue(
            missDebugRun.output.contains("[:generateApi:metalava] Worker build cache MISS for key $keyV2"),
            missDebugRun.output,
        )
        assertTrue(
            missDebugRun.output.contains("[:generateApi:metalava] Worker build cache stored entry for key $keyV2"),
            missDebugRun.output,
        )

        // 4. --rerun-tasks with -Dorg.gradle.caching.debug=true logs skipped lookup reason + stored entry.
        val rerunDebugRun = runGradle("generateApi", "--rerun-tasks", "-Dorg.gradle.caching.debug=true")
        assertTrue(rerunDebugRun.output.contains("Reusing configuration cache."), rerunDebugRun.output)
        assertTrue(
            rerunDebugRun.output.contains(
                "[:generateApi:metalava] Worker build cache lookup skipped for key $keyV2: Executed with '--rerun-tasks'."
            ),
            rerunDebugRun.output,
        )
        assertTrue(
            rerunDebugRun.output.contains(
                "[:generateApi:metalava] Worker build cache stored entry for key $keyV2"
            ),
            rerunDebugRun.output,
        )

        // 5. --no-build-cache with -Dorg.gradle.caching.debug=true logs disabled status.
        assertTrue(projectDir.resolve("api").deleteRecursively())
        val disabledDebugRun = runGradle("generateApi", "--no-build-cache", "-Dorg.gradle.caching.debug=true")
        assertTrue(disabledDebugRun.output.contains("Reusing configuration cache."), disabledDebugRun.output)
        assertTrue(
            disabledDebugRun.output.contains(
                "[:generateApi:metalava] Worker build cache disabled (skipping lookup and store)"
            ),
            disabledDebugRun.output,
        )
    }

    private fun writeGradleProperties(projectDir: File) {
        projectDir.resolve("gradle.properties").writeText(
            """
            org.gradle.caching=true
            org.gradle.configuration-cache=true
            """.trimIndent()
        )
    }

    private fun settingsWithLocalCache(
        projectName: String,
        localCacheDir: File,
        includes: List<String> = emptyList(),
    ): String = buildString {
        appendLine("import java.io.File")
        appendLine()
        appendLine("dependencyResolutionManagement {")
        appendLine("    repositories {")
        appendLine("        google()")
        appendLine("        mavenCentral()")
        appendLine("    }")
        appendLine("}")
        appendLine()
        appendLine("""rootProject.name = "$projectName"""")
        if (includes.isNotEmpty()) {
            appendLine("include(${includes.joinToString(", ") { "\"$it\"" }})")
        }
        appendLine()
        appendLine("buildCache {")
        appendLine("    local {")
        appendLine("""        directory = File("${localCacheDir.invariantSeparatorsPath}")""")
        appendLine("    }")
        appendLine("}")
    }

    private fun javaLibraryPluginBuild(): String = """
        plugins {
            id("java-library")
            id("MyProjectPlugin")
        }
    """.trimIndent()

    private fun writeJavaGreeter(
        projectDir: File,
        className: String = "Greeter",
        version: Int,
    ) {
        val src = projectDir.resolve("src/main/java/org/example/$className.java")
        src.parentFile.mkdirs()
        val extraMethod = if (version >= 2) {
            """

                public String farewell(String name) {
                    return "Bye, " + name;
                }"""
        } else {
            ""
        }
        src.writeText(
            """
            package org.example;

            public class $className {
                public String greet(String name) {
                    return "Hello, " + name;
                }$extraMethod
            }
            """.trimIndent()
        )
    }
}
