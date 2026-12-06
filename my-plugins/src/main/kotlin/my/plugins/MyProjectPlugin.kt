package my.plugins

import my.plugins.workercache.WorkerCacheBuildService
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.SourceDirectorySet
import org.gradle.api.plugins.JavaPluginExtension

class MyProjectPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        WorkerCacheBuildService.registerIfAbsent(project.gradle)

        val defaultMetalavaDependency = project.dependencies.create(DEFAULT_METALAVA_DEPENDENCY)
        val metalavaDependencies = project.configurations.dependencyScope("metalava") { config ->
            config.defaultDependencies { deps ->
                deps.add(defaultMetalavaDependency)
            }
        }
        val metalavaClasspath = project.configurations.resolvable("metalavaClasspath") { config ->
            config.extendsFrom(metalavaDependencies.get())
        }

        val generateApi = project.tasks.register(
            "generateApi",
            MetalavaTask::class.java,
        ) { task ->
            task.group = "API"
            task.description = "Generates API signature file using build cache lookups directly in the task action."
            task.metalavaClasspath.from(metalavaClasspath)
            task.outputFile.convention(project.layout.projectDirectory.file("api/current.txt"))
        }

        project.plugins.withId("java") {
            val javaExtension = project.extensions.getByType(JavaPluginExtension::class.java)
            val mainSourceSet = javaExtension.sourceSets.named("main")
            val javaSources = mainSourceSet.map { it.java.sourceDirectories }
            val compileClasspath = mainSourceSet.map { it.compileClasspath }
            generateApi.configure { task ->
                task.sourcePaths.from(javaSources)
                task.dependencyClasspath.from(compileClasspath)
            }
        }

        project.plugins.withId("org.jetbrains.kotlin.jvm") {
            val javaExtension = project.extensions.getByType(JavaPluginExtension::class.java)
            val mainSourceSet = javaExtension.sourceSets.named("main")
            val kotlinSources = mainSourceSet.map { sourceSet ->
                (sourceSet.extensions.findByName("kotlin") as? SourceDirectorySet)
                    ?.sourceDirectories
                    ?: emptyList<Any>()
            }
            generateApi.configure { task ->
                task.sourcePaths.from(kotlinSources)
            }
        }
    }

    companion object {
        const val DEFAULT_METALAVA_DEPENDENCY = "com.android.tools.metalava:metalava:1.0.0-alpha16"
    }
}
