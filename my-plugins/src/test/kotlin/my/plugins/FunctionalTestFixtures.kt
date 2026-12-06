package my.plugins

import java.io.File
import java.util.zip.GZIPInputStream
import kotlin.test.assertTrue
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner

internal object FunctionalTestFixtures {

    private val CACHE_KEY_PATTERN = Regex("[0-9a-f]{32}")

    val kotlinPluginVersion: String =
        System.getProperty("test.kotlin.version") ?: KotlinVersion.CURRENT.toString()

    fun writeGradleProperties(projectDir: File) {
        projectDir.resolve("gradle.properties").writeText(
            """
            org.gradle.caching=true
            org.gradle.configuration-cache=true
            """.trimIndent()
        )
    }

    fun writeSettings(
        projectDir: File,
        projectName: String,
        localCacheDir: File,
        remoteCacheDir: File? = null,
        includes: List<String> = emptyList(),
    ) {
        projectDir.resolve("settings.gradle.kts").writeText(
            buildString {
                appendLine("import java.io.File")
                if (remoteCacheDir != null) {
                    appendLine("import org.gradle.caching.local.DirectoryBuildCache")
                }
                appendLine()
                appendLine("pluginManagement {")
                appendLine("    repositories {")
                appendLine("        google()")
                appendLine("        mavenCentral()")
                appendLine("        gradlePluginPortal()")
                appendLine("    }")
                appendLine("}")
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
                appendLine("        isPush = true")
                appendLine("    }")
                if (remoteCacheDir != null) {
                    appendLine("    remote(DirectoryBuildCache::class.java) {")
                    appendLine("""        directory = File("${remoteCacheDir.invariantSeparatorsPath}")""")
                    appendLine("        isPush = true")
                    appendLine("    }")
                }
                appendLine("}")
            }
        )
    }

    fun writeJavaPluginBuild(projectDir: File, javaPlugin: String = "java-library") {
        projectDir.resolve("build.gradle.kts").writeText(
            """
            plugins {
                id("$javaPlugin")
                id("MyProjectPlugin")
            }
            """.trimIndent()
        )
    }

    fun writeKotlinPluginBuild(projectDir: File, kotlinVersion: String = kotlinPluginVersion) {
        projectDir.resolve("build.gradle.kts").writeText(
            """
            plugins {
                id("java-library")
                id("org.jetbrains.kotlin.jvm") version "$kotlinVersion"
                id("MyProjectPlugin")
            }
            """.trimIndent()
        )
    }

    fun writeJavaGreeter(
        projectDir: File,
        className: String = "Greeter",
        version: Int = 1,
    ) {
        val src = projectDir.resolve("src/main/java/org/example/$className.java")
        src.parentFile.mkdirs()
        val body = if (version >= 2) {
            """
                public String greet(String name) {
                    return "Hello, " + name;
                }

                public String farewell(String name) {
                    return "Bye, " + name;
                }
            """.trimIndent()
        } else {
            """
                public String greet(String name) {
                    return formatGreeting(name);
                }

                private String formatGreeting(String name) {
                    return "Hello, " + name;
                }
            """.trimIndent()
        }
        src.writeText(
            """
            package org.example;

            public class $className {
            ${body.prependIndent("    ")}
            }
            """.trimIndent()
        )
    }

    fun writeKotlinLibrary(projectDir: File) {
        val ktSrc = projectDir.resolve("src/main/kotlin/org/example/Library.kt")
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

    fun runGradle(
        projectDir: File,
        vararg args: String,
        pluginClasspath: List<File>? = null,
    ): BuildResult {
        val runner = GradleRunner.create()
            .withProjectDir(projectDir)
            .withArguments(*args)
        if (pluginClasspath != null) {
            runner.withPluginClasspath(pluginClasspath)
        } else {
            runner.withPluginClasspath()
        }
        return runner.build()
    }

    fun cacheEntryFiles(cacheDir: File): List<File> =
        cacheDir.listFiles().orEmpty().filter { it.isFile && CACHE_KEY_PATTERN.matches(it.name) }

    fun cacheContains(cacheDir: File, needle: String): Boolean =
        cacheEntryFiles(cacheDir).any { file ->
            val text = GZIPInputStream(file.inputStream()).use { it.readBytes().decodeToString() }
            text.contains(needle) || text.contains(needle.replace(":", "\\:"))
        }

    fun wipeDir(dir: File) {
        assertTrue(dir.deleteRecursively(), "Expected ${dir.absolutePath} to be deleted")
        dir.mkdirs()
    }
}
