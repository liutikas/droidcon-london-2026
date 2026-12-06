package my.plugins

import java.io.File
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.gradle.testkit.runner.GradleRunner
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
        projectDir.resolve("settings.gradle.kts").writeText(
            settingsWithFileRemoteCache(
                projectName = "empty-api-project",
                localCacheDir = localCacheDir,
                remoteCacheDir = remoteCacheDir,
            )
        )
        projectDir.resolve("build.gradle.kts").writeText(
            """
            plugins {
                id("java")
                id("MyProjectPlugin")
            }
            """.trimIndent()
        )

        val run1 = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments("generateApi")
            .build()

        assertEquals(TaskOutcome.SUCCESS, run1.task(":generateApi")?.outcome, run1.output)
        val apiFile = projectDir.resolve("api/current.txt")
        assertTrue(apiFile.isFile, "Expected api/current.txt to be created")
        assertEquals("// Signature format: 4.0\n", apiFile.readText())

        // Second run reuses configuration cache and stays up-to-date.
        val run2 = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments("generateApi")
            .build()

        assertEquals(TaskOutcome.UP_TO_DATE, run2.task(":generateApi")?.outcome, run2.output)
        assertTrue(run2.output.contains("Reusing configuration cache."), run2.output)
    }

    @Test
    fun `generates java signature file and caches directly across local and remote build caches`() {
        val projectDir = tempDir.resolve("java-project").apply { mkdirs() }
        val localCacheDir = tempDir.resolve("local-cache").apply { mkdirs() }
        val remoteCacheDir = tempDir.resolve("remote-cache").apply { mkdirs() }

        writeGradleProperties(projectDir)
        projectDir.resolve("settings.gradle.kts").writeText(
            settingsWithFileRemoteCache(
                projectName = "metalava-java-api",
                localCacheDir = localCacheDir,
                remoteCacheDir = remoteCacheDir,
            )
        )
        projectDir.resolve("build.gradle.kts").writeText(
            """
            plugins {
                id("java-library")
                id("MyProjectPlugin")
            }
            """.trimIndent()
        )

        val greeterV1 = """
            package org.example;

            public class Greeter {
                public String greet(String name) {
                    return formatGreeting(name);
                }

                private String formatGreeting(String name) {
                    return "Hello, " + name;
                }
            }
        """.trimIndent()
        val greeterV2 = """
            package org.example;

            public class Greeter {
                public String greet(String name) {
                    return "Hello, " + name;
                }

                public String farewell(String name) {
                    return "Bye, " + name;
                }
            }
        """.trimIndent()

        val javaSrc = projectDir.resolve("src/main/java/org/example/Greeter.java")
        javaSrc.parentFile.mkdirs()
        javaSrc.writeText(greeterV1)

        val apiDir = projectDir.resolve("api")
        val apiFile = apiDir.resolve("current.txt")

        fun runTask(vararg extraArgs: String) = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(listOf("generateApi") + extraArgs + "--info")
            .build()

        // 1. Cold build: misses, runs Metalava, stores entry in local + remote cache.
        val run1 = runTask()
        assertEquals(TaskOutcome.SUCCESS, run1.task(":generateApi")?.outcome, run1.output)
        assertTrue(
            run1.output.contains("Metalava completed: MISS_STORED"),
            run1.output,
        )
        assertTrue(apiFile.isFile, "Expected api/current.txt to be created")
        val sigV1 = apiFile.readText()
        assertTrue(sigV1.startsWith("// Signature format: 4.0"), sigV1)
        assertTrue(sigV1.contains("package org.example"), sigV1)
        assertTrue(sigV1.contains("public class Greeter"), sigV1)
        assertTrue(sigV1.contains("greet"), sigV1)
        assertFalse(sigV1.contains("formatGreeting"), sigV1)
        assertFalse(sigV1.contains("farewell"), sigV1)

        // Confirm remote build cache contains the task-action entry metadata.
        val remoteArchivesText = cacheEntryFiles(remoteCacheDir).map { file ->
            GZIPInputStream(file.inputStream()).use { it.readBytes().decodeToString() }
        }
        assertTrue(
            remoteArchivesText.any {
                it.contains(":generateApi:metalava") ||
                    it.contains("\\:generateApi\\:metalava")
            },
            "Expected cache entry metadata in remote cache",
        )

        // 2. Clean re-run with output intact -> UP-TO-DATE + configuration cache reused.
        val run2 = runTask()
        assertEquals(TaskOutcome.UP_TO_DATE, run2.task(":generateApi")?.outcome, run2.output)
        assertTrue(run2.output.contains("Reusing configuration cache."), run2.output)

        // 3. Delete entire api/ directory -> cache HIT from local cache.
        assertTrue(apiDir.deleteRecursively())
        val run3 = runTask()
        assertEquals(TaskOutcome.SUCCESS, run3.task(":generateApi")?.outcome, run3.output)
        assertTrue(run3.output.contains("Reusing configuration cache."), run3.output)
        assertTrue(
            run3.output.contains("Metalava completed: HIT"),
            run3.output,
        )
        assertEquals(sigV1, apiFile.readText())

        // 4. Wipe local cache & delete api/ directory -> cache HIT from remote cache.
        assertTrue(localCacheDir.deleteRecursively())
        localCacheDir.mkdirs()
        assertTrue(apiDir.deleteRecursively())
        val run4 = runTask()
        assertEquals(TaskOutcome.SUCCESS, run4.task(":generateApi")?.outcome, run4.output)
        assertTrue(run4.output.contains("Reusing configuration cache."), run4.output)
        assertTrue(
            run4.output.contains("Metalava completed: HIT"),
            run4.output,
        )
        assertEquals(sigV1, apiFile.readText())

        // 5. Edit source -> cache MISS, regenerates with new API method.
        javaSrc.writeText(greeterV2)
        val run5 = runTask()
        assertEquals(TaskOutcome.SUCCESS, run5.task(":generateApi")?.outcome, run5.output)
        assertTrue(
            run5.output.contains("Metalava completed: MISS_STORED"),
            run5.output,
        )
        assertTrue(apiFile.readText().contains("farewell"), apiFile.readText())

        // 6. Revert source back to v1 -> cache HIT restores v1 signature.
        javaSrc.writeText(greeterV1)
        val run6 = runTask()
        assertEquals(TaskOutcome.SUCCESS, run6.task(":generateApi")?.outcome, run6.output)
        assertTrue(
            run6.output.contains("Metalava completed: HIT"),
            run6.output,
        )
        assertEquals(sigV1, apiFile.readText())

        // 7. --rerun-tasks reuses configuration cache and skips loading from the warm cache.
        val run7 = runTask("--rerun-tasks")
        assertEquals(TaskOutcome.SUCCESS, run7.task(":generateApi")?.outcome, run7.output)
        assertTrue(run7.output.contains("Reusing configuration cache."), run7.output)
        assertTrue(
            run7.output.contains("Metalava completed: MISS_STORED"),
            run7.output,
        )
        assertEquals(sigV1, apiFile.readText())

        // 8. --rerun skips UP-TO-DATE and skips loading from the warm cache, while still storing.
        assertTrue(localCacheDir.deleteRecursively())
        localCacheDir.mkdirs()
        assertTrue(remoteCacheDir.deleteRecursively())
        remoteCacheDir.mkdirs()
        val run8 = runTask("--rerun")
        assertEquals(TaskOutcome.SUCCESS, run8.task(":generateApi")?.outcome, run8.output)
        assertTrue(
            run8.output.contains("Metalava completed: MISS_STORED"),
            run8.output,
        )
        assertTrue(
            cacheEntryFiles(remoteCacheDir).isNotEmpty(),
            "Expected --rerun to store entry in remote build cache",
        )

        // 9. --no-build-cache reuses configuration cache, bypasses warm cache, and does not store.
        assertTrue(apiDir.deleteRecursively())
        val run9 = runTask("--no-build-cache")
        assertEquals(TaskOutcome.SUCCESS, run9.task(":generateApi")?.outcome, run9.output)
        assertTrue(run9.output.contains("Reusing configuration cache."), run9.output)
        assertTrue(
            run9.output.contains("Metalava completed: MISS_UNCACHED"),
            run9.output,
        )
        assertEquals(sigV1, apiFile.readText())

        assertTrue(localCacheDir.deleteRecursively())
        localCacheDir.mkdirs()
        assertTrue(remoteCacheDir.deleteRecursively())
        remoteCacheDir.mkdirs()
        assertTrue(apiDir.deleteRecursively())
        val run10 = runTask("--no-build-cache")
        assertEquals(TaskOutcome.SUCCESS, run10.task(":generateApi")?.outcome, run10.output)
        assertTrue(run10.output.contains("Reusing configuration cache."), run10.output)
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
            dir.resolve("settings.gradle.kts").writeText(
                settingsWithFileRemoteCache(
                    projectName = "kotlin-relocatable-api",
                    localCacheDir = localCacheDir,
                    remoteCacheDir = remoteCacheDir,
                )
            )
            dir.resolve("build.gradle.kts").writeText(
                """
                plugins {
                    id("java-library")
                    id("org.jetbrains.kotlin.jvm") version "2.4.21"
                    id("MyProjectPlugin")
                }
                """.trimIndent()
            )
            val ktSrc = dir.resolve("src/main/kotlin/org/example/Library.kt")
            ktSrc.parentFile.mkdirs()
            ktSrc.writeText(
                """
                package org.example

                class Library {
                    fun someLibraryMethod(): Boolean = true
                    internal fun hiddenMethod(): Int = 42
                }
                """.trimIndent()
            )
        }

        setupKotlinProject(checkoutA, localCacheA)
        setupKotlinProject(checkoutB, localCacheB)

        val runA = GradleRunner.create()
            .withProjectDir(checkoutA)
            .withPluginClasspath()
            .withArguments("generateApi")
            .build()
        assertEquals(TaskOutcome.SUCCESS, runA.task(":generateApi")?.outcome, runA.output)
        assertTrue(
            runA.output.contains("Metalava completed: MISS_STORED"),
            runA.output,
        )

        val runB = GradleRunner.create()
            .withProjectDir(checkoutB)
            .withPluginClasspath()
            .withArguments("generateApi")
            .build()
        assertEquals(TaskOutcome.SUCCESS, runB.task(":generateApi")?.outcome, runB.output)
        assertTrue(
            runB.output.contains("Metalava completed: HIT"),
            runB.output,
        )

        val sigA = checkoutA.resolve("api/current.txt").readText()
        val sigB = checkoutB.resolve("api/current.txt").readText()
        assertTrue(sigA.startsWith("// Signature format: 4.0"), sigA)
        assertTrue(sigA.contains("package org.example"), sigA)
        assertTrue(sigA.contains("public final class Library"), sigA)
        assertTrue(sigA.contains("method public boolean someLibraryMethod();"), sigA)
        assertFalse(sigA.contains("hiddenMethod"), sigA)
        assertEquals(sigA, sigB)
    }

    private fun writeGradleProperties(projectDir: File) {
        projectDir.resolve("gradle.properties").writeText(
            """
            org.gradle.caching=true
            org.gradle.configuration-cache=true
            """.trimIndent()
        )
    }

    private fun cacheEntryFiles(cacheDir: File): List<File> =
        cacheDir.listFiles().orEmpty().filter { it.isFile && CACHE_KEY_PATTERN.matches(it.name) }

    private fun settingsWithFileRemoteCache(
        projectName: String,
        localCacheDir: File,
        remoteCacheDir: File,
    ): String = """
        import java.io.File
        import org.gradle.caching.local.DirectoryBuildCache

        pluginManagement {
            repositories {
                google()
                mavenCentral()
                gradlePluginPortal()
            }
        }

        dependencyResolutionManagement {
            repositories {
                google()
                mavenCentral()
            }
        }

        rootProject.name = "$projectName"

        buildCache {
            local {
                directory = File("${localCacheDir.invariantSeparatorsPath}")
                isPush = true
            }
            remote(DirectoryBuildCache::class.java) {
                directory = File("${remoteCacheDir.invariantSeparatorsPath}")
                isPush = true
            }
        }
    """.trimIndent()

    companion object {
        private val CACHE_KEY_PATTERN = Regex("[0-9a-f]{32}")
    }
}
