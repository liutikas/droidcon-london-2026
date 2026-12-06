package my.plugins

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import my.plugins.FunctionalTestFixtures.cacheContains
import my.plugins.FunctionalTestFixtures.cacheEntryFiles
import my.plugins.FunctionalTestFixtures.runGradle
import my.plugins.FunctionalTestFixtures.wipeDir
import my.plugins.FunctionalTestFixtures.writeGradleProperties
import my.plugins.FunctionalTestFixtures.writeJavaGreeter
import my.plugins.FunctionalTestFixtures.writeJavaPluginBuild
import my.plugins.FunctionalTestFixtures.writeKotlinLibrary
import my.plugins.FunctionalTestFixtures.writeKotlinPluginBuild
import my.plugins.FunctionalTestFixtures.writeSettings
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.io.TempDir

class MetalavaTaskFunctionalTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `writes empty signature file when project has no sources`() {
        val projectDir = tempDir.resolve("empty-project").apply { mkdirs() }
        val localCacheDir = tempDir.resolve("empty-local-cache").apply { mkdirs() }
        val remoteCacheDir = tempDir.resolve("empty-remote-cache").apply { mkdirs() }

        writeGradleProperties(projectDir)
        writeSettings(projectDir, "empty-api-project", localCacheDir, remoteCacheDir)
        writeJavaPluginBuild(projectDir, javaPlugin = "java")

        val run1 = runGradle(projectDir, "generateApi")
        assertEquals(TaskOutcome.SUCCESS, run1.task(":generateApi")?.outcome, run1.output)
        val apiFile = projectDir.resolve("api/current.txt")
        assertTrue(apiFile.isFile, "Expected api/current.txt to be created")
        assertEquals("// Signature format: 4.0\n", apiFile.readText())

        // Second run reuses configuration cache and stays up-to-date.
        val run2 = runGradle(projectDir, "generateApi")
        assertEquals(TaskOutcome.UP_TO_DATE, run2.task(":generateApi")?.outcome, run2.output)
        assertTrue(run2.output.contains("Reusing configuration cache."), run2.output)
    }

    @Test
    fun `generates java signature file and hits local and remote build caches`() {
        val projectDir = tempDir.resolve("java-project").apply { mkdirs() }
        val localCacheDir = tempDir.resolve("local-cache").apply { mkdirs() }
        val remoteCacheDir = tempDir.resolve("remote-cache").apply { mkdirs() }

        writeGradleProperties(projectDir)
        writeSettings(projectDir, "metalava-java-api", localCacheDir, remoteCacheDir)
        writeJavaPluginBuild(projectDir)
        writeJavaGreeter(projectDir, version = 1)

        val apiDir = projectDir.resolve("api")
        val apiFile = apiDir.resolve("current.txt")

        // 1. Cold build: misses, runs Metalava, stores entry in local + remote cache.
        val run1 = runGradle(projectDir, "generateApi", "--info")
        assertEquals(TaskOutcome.SUCCESS, run1.task(":generateApi")?.outcome, run1.output)
        assertTrue(run1.output.contains("Metalava completed: MISS_STORED"), run1.output)
        assertTrue(apiFile.isFile, "Expected api/current.txt to be created")

        val sigV1 = apiFile.readText()
        assertTrue(sigV1.startsWith("// Signature format: 4.0"), sigV1)
        assertTrue(sigV1.contains("package org.example"), sigV1)
        assertTrue(sigV1.contains("public class Greeter"), sigV1)
        assertTrue(sigV1.contains("greet"), sigV1)
        assertFalse(sigV1.contains("formatGreeting"), sigV1)
        assertFalse(sigV1.contains("farewell"), sigV1)
        assertTrue(
            cacheContains(remoteCacheDir, ":generateApi:metalava"),
            "Expected cache entry metadata in remote cache",
        )

        // 2. Clean re-run with output intact -> UP-TO-DATE + configuration cache reused.
        val run2 = runGradle(projectDir, "generateApi", "--info")
        assertEquals(TaskOutcome.UP_TO_DATE, run2.task(":generateApi")?.outcome, run2.output)
        assertTrue(run2.output.contains("Reusing configuration cache."), run2.output)

        // 3. Delete entire api/ directory -> cache HIT from local cache.
        assertTrue(apiDir.deleteRecursively())
        val run3 = runGradle(projectDir, "generateApi", "--info")
        assertEquals(TaskOutcome.SUCCESS, run3.task(":generateApi")?.outcome, run3.output)
        assertTrue(run3.output.contains("Reusing configuration cache."), run3.output)
        assertTrue(run3.output.contains("Metalava completed: HIT"), run3.output)
        assertEquals(sigV1, apiFile.readText())

        // 4. Wipe local cache & delete api/ directory -> cache HIT from remote cache.
        wipeDir(localCacheDir)
        assertTrue(apiDir.deleteRecursively())
        val run4 = runGradle(projectDir, "generateApi", "--info")
        assertEquals(TaskOutcome.SUCCESS, run4.task(":generateApi")?.outcome, run4.output)
        assertTrue(run4.output.contains("Reusing configuration cache."), run4.output)
        assertTrue(run4.output.contains("Metalava completed: HIT"), run4.output)
        assertEquals(sigV1, apiFile.readText())
    }

    @Test
    fun `invalidates cache on java source changes and restores prior signature on revert`() {
        val projectDir = tempDir.resolve("java-invalidation-project").apply { mkdirs() }
        val localCacheDir = tempDir.resolve("invalidation-local-cache").apply { mkdirs() }
        val remoteCacheDir = tempDir.resolve("invalidation-remote-cache").apply { mkdirs() }

        writeGradleProperties(projectDir)
        writeSettings(projectDir, "metalava-java-invalidation", localCacheDir, remoteCacheDir)
        writeJavaPluginBuild(projectDir)
        writeJavaGreeter(projectDir, version = 1)

        val apiFile = projectDir.resolve("api/current.txt")

        // 1. Cold build for v1.
        val run1 = runGradle(projectDir, "generateApi")
        assertEquals(TaskOutcome.SUCCESS, run1.task(":generateApi")?.outcome, run1.output)
        assertTrue(run1.output.contains("Metalava completed: MISS_STORED"), run1.output)
        val sigV1 = apiFile.readText()

        // 2. Edit source -> cache MISS, regenerates with new API method.
        writeJavaGreeter(projectDir, version = 2)
        val run2 = runGradle(projectDir, "generateApi")
        assertEquals(TaskOutcome.SUCCESS, run2.task(":generateApi")?.outcome, run2.output)
        assertTrue(run2.output.contains("Metalava completed: MISS_STORED"), run2.output)
        assertTrue(apiFile.readText().contains("farewell"), apiFile.readText())

        // 3. Revert source back to v1 -> cache HIT restores v1 signature.
        writeJavaGreeter(projectDir, version = 1)
        val run3 = runGradle(projectDir, "generateApi")
        assertEquals(TaskOutcome.SUCCESS, run3.task(":generateApi")?.outcome, run3.output)
        assertTrue(run3.output.contains("Metalava completed: HIT"), run3.output)
        assertEquals(sigV1, apiFile.readText())
    }

    @Test
    fun `respects --rerun-tasks, --rerun, and --no-build-cache against remote build cache`() {
        val projectDir = tempDir.resolve("remote-flags-project").apply { mkdirs() }
        val localCacheDir = tempDir.resolve("remote-flags-local-cache").apply { mkdirs() }
        val remoteCacheDir = tempDir.resolve("remote-flags-remote-cache").apply { mkdirs() }

        writeGradleProperties(projectDir)
        writeSettings(projectDir, "metalava-remote-flags", localCacheDir, remoteCacheDir)
        writeJavaPluginBuild(projectDir)
        writeJavaGreeter(projectDir, version = 1)

        val apiDir = projectDir.resolve("api")
        val apiFile = apiDir.resolve("current.txt")

        // 1. Cold build populates local + remote caches and stores configuration cache.
        val cold = runGradle(projectDir, "generateApi")
        assertEquals(TaskOutcome.SUCCESS, cold.task(":generateApi")?.outcome, cold.output)
        assertTrue(cold.output.contains("Metalava completed: MISS_STORED"), cold.output)
        val sigV1 = apiFile.readText()

        // 2. --rerun-tasks reuses configuration cache and skips loading from the warm cache.
        val rerunTasks = runGradle(projectDir, "generateApi", "--rerun-tasks")
        assertEquals(TaskOutcome.SUCCESS, rerunTasks.task(":generateApi")?.outcome, rerunTasks.output)
        assertTrue(rerunTasks.output.contains("Reusing configuration cache."), rerunTasks.output)
        assertTrue(rerunTasks.output.contains("Metalava completed: MISS_STORED"), rerunTasks.output)
        assertEquals(sigV1, apiFile.readText())

        // 3. --rerun skips UP-TO-DATE and cache lookup while still storing to remote cache.
        wipeDir(localCacheDir)
        wipeDir(remoteCacheDir)
        val rerun = runGradle(projectDir, "generateApi", "--rerun")
        assertEquals(TaskOutcome.SUCCESS, rerun.task(":generateApi")?.outcome, rerun.output)
        assertTrue(rerun.output.contains("Metalava completed: MISS_STORED"), rerun.output)
        assertTrue(
            cacheEntryFiles(remoteCacheDir).isNotEmpty(),
            "Expected --rerun to store entry in remote build cache",
        )

        // 4. --no-build-cache reuses configuration cache, bypasses warm cache, and does not store.
        assertTrue(apiDir.deleteRecursively())
        val noCacheWarm = runGradle(projectDir, "generateApi", "--no-build-cache")
        assertEquals(TaskOutcome.SUCCESS, noCacheWarm.task(":generateApi")?.outcome, noCacheWarm.output)
        assertTrue(noCacheWarm.output.contains("Reusing configuration cache."), noCacheWarm.output)
        assertTrue(noCacheWarm.output.contains("Metalava completed: MISS_UNCACHED"), noCacheWarm.output)
        assertEquals(sigV1, apiFile.readText())

        wipeDir(localCacheDir)
        wipeDir(remoteCacheDir)
        assertTrue(apiDir.deleteRecursively())
        val noCacheEmpty = runGradle(projectDir, "generateApi", "--no-build-cache")
        assertEquals(TaskOutcome.SUCCESS, noCacheEmpty.task(":generateApi")?.outcome, noCacheEmpty.output)
        assertTrue(noCacheEmpty.output.contains("Reusing configuration cache."), noCacheEmpty.output)
        assertTrue(
            cacheEntryFiles(remoteCacheDir).isEmpty(),
            "Expected --no-build-cache not to store any remote cache entry",
        )
    }

    @Test
    fun `generates kotlin signature file and relocates cache hits across checkouts`() {
        val remoteCacheDir = tempDir.resolve("shared-remote-cache").apply { mkdirs() }
        val checkoutA = tempDir.resolve("checkout-a").apply { mkdirs() }
        val checkoutB = tempDir.resolve("nested/dir/checkout-b").apply { mkdirs() }
        val localCacheA = tempDir.resolve("local-cache-a").apply { mkdirs() }
        val localCacheB = tempDir.resolve("local-cache-b").apply { mkdirs() }

        fun setupKotlinProject(dir: File, localCacheDir: File) {
            writeGradleProperties(dir)
            writeSettings(dir, "kotlin-relocatable-api", localCacheDir, remoteCacheDir)
            writeKotlinPluginBuild(dir)
            writeKotlinLibrary(dir)
        }

        setupKotlinProject(checkoutA, localCacheA)
        setupKotlinProject(checkoutB, localCacheB)

        val runA = runGradle(checkoutA, "generateApi")
        assertEquals(TaskOutcome.SUCCESS, runA.task(":generateApi")?.outcome, runA.output)
        assertTrue(runA.output.contains("Metalava completed: MISS_STORED"), runA.output)

        val runB = runGradle(checkoutB, "generateApi")
        assertEquals(TaskOutcome.SUCCESS, runB.task(":generateApi")?.outcome, runB.output)
        assertTrue(runB.output.contains("Metalava completed: HIT"), runB.output)

        val sigA = checkoutA.resolve("api/current.txt").readText()
        val sigB = checkoutB.resolve("api/current.txt").readText()
        assertTrue(sigA.startsWith("// Signature format: 4.0"), sigA)
        assertTrue(sigA.contains("package org.example"), sigA)
        assertTrue(sigA.contains("public final class Library"), sigA)
        assertTrue(sigA.contains("method public boolean someLibraryMethod();"), sigA)
        assertFalse(sigA.contains("hiddenMethod"), sigA)
        assertEquals(sigA, sigB)
    }
}
