package my.plugins

import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject
import my.plugins.workercache.InputTreeSpec
import my.plugins.workercache.OutputTreeSpec
import my.plugins.workercache.WorkerCacheBuildService
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.ProjectLayout
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.services.ServiceReference
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.IgnoreEmptyDirectories
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.internal.file.TreeType
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault

/**
 * Generates a Metalava API signature file using [WorkerCacheBuildService] directly inside
 * [generateApi] without submitting work through Gradle's Worker API.
 */
@DisableCachingByDefault(because = "Cached directly inside task action via WorkerCacheBuildService")
abstract class MetalavaTask : DefaultTask() {

    /** Classpath containing Metalava and its dependencies. */
    @get:Classpath
    abstract val metalavaClasspath: ConfigurableFileCollection

    /** Source root directories against which the API signature will be generated. */
    @get:InputFiles
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourcePaths: ConfigurableFileCollection

    /** Optional boot classpath (e.g., Android's `android.jar`). */
    @get:Classpath
    abstract val bootClasspath: ConfigurableFileCollection

    /** Dependencies (compiled classes) of the project. */
    @get:Classpath
    abstract val dependencyClasspath: ConfigurableFileCollection

    /**
     * Optional JDK home directory passed via `--jdk-home` when [bootClasspath] is empty.
     * Defaults to the executing JVM's `java.home`.
     */
    @get:Internal
    abstract val jdkHome: DirectoryProperty

    /** Signature file format version (e.g., `4.0`, `5.0`). */
    @get:Input
    abstract val signatureFormat: Property<String>

    /** Optional Java source level passed to Metalava via `--java-source`. */
    @get:Optional
    @get:Input
    abstract val javaSourceLevel: Property<String>

    /** Optional Kotlin source level passed to Metalava via `--kotlin-source`. */
    @get:Optional
    @get:Input
    abstract val kotlinSourceLevel: Property<String>

    /** Output file where the generated API signature is written (e.g., `api/current.txt`). */
    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @get:ServiceReference(WorkerCacheBuildService.NAME)
    abstract val workerCacheService: Property<WorkerCacheBuildService>

    @get:Inject
    protected abstract val execOperations: ExecOperations

    @get:Inject
    protected abstract val projectLayout: ProjectLayout

    init {
        signatureFormat.convention(DEFAULT_SIGNATURE_FORMAT)
    }

    @TaskAction
    fun generateApi() {
        val existingSourceDirs = sourcePaths.files
            .filter { it.exists() }
            .sortedBy { it.absolutePath }
        existingSourceDirs.forEach { path ->
            check(path.isDirectory) {
                "sourcePaths entries must be source root directories, got: ${path.absolutePath}"
            }
        }

        val apiFile = outputFile.get().asFile
        val format = signatureFormat.get()
        if (existingSourceDirs.none(::containsMetalavaSourceFiles)) {
            apiFile.parentFile?.mkdirs()
            apiFile.writeText("// Signature format: $format\n")
            return
        }

        val metalavaFiles = metalavaClasspath.files
        check(metalavaFiles.isNotEmpty()) {
            "metalavaClasspath must not be empty when running $name."
        }

        val bootClasspathFiles = bootClasspath.files.filter { it.exists() }
        val dependencyClasspathFiles = dependencyClasspath.files.filter { it.exists() }

        val args = buildMetalavaArgs(
            existingSourceDirs = existingSourceDirs,
            bootClasspath = bootClasspathFiles,
            dependencyClasspath = dependencyClasspathFiles,
            jdkHome = jdkHome.orNull?.asFile,
            signatureFormat = format,
            javaSourceLevel = javaSourceLevel.orNull,
            kotlinSourceLevel = kotlinSourceLevel.orNull,
            outputFile = apiFile,
        )

        val scalarInputs = buildMetalavaCacheScalarInputs(
            signatureFormat = format,
            useJdkHome = bootClasspathFiles.isEmpty(),
            javaSourceLevel = javaSourceLevel.orNull,
            kotlinSourceLevel = kotlinSourceLevel.orNull,
        )
        val inputTrees = buildMetalavaCacheInputTrees(
            sourceDirs = existingSourceDirs,
            projectDir = projectLayout.projectDirectory.asFile,
            metalavaClasspath = metalavaFiles,
            bootClasspath = bootClasspathFiles,
            dependencyClasspath = dependencyClasspathFiles,
        )
        val outputs = listOf(
            OutputTreeSpec(
                name = "outputFile",
                type = TreeType.FILE,
                root = apiFile,
            ),
        )

        apiFile.parentFile?.mkdirs()

        val taskPath = path
        val outcome = workerCacheService.get().workerCache.executeCached(
            identity = "$taskPath:metalava",
            workerClass = MetalavaTask::class.java,
            scalarInputs = scalarInputs,
            inputTrees = inputTrees,
            outputs = outputs,
        ) {
            executeMetalava(
                execOperations = execOperations,
                metalavaClasspath = metalavaFiles,
                args = args,
            )
        }

        logger.lifecycle("[{}] Metalava completed: {}", taskPath, outcome)
    }

    companion object {
        const val DEFAULT_SIGNATURE_FORMAT = "4.0"
    }
}

private fun containsMetalavaSourceFiles(directory: File): Boolean =
    directory.walkTopDown().any { it.isFile && (it.extension == "java" || it.extension == "kt") }

private fun buildMetalavaArgs(
    existingSourceDirs: List<File>,
    bootClasspath: Collection<File>,
    dependencyClasspath: Collection<File>,
    jdkHome: File?,
    signatureFormat: String,
    javaSourceLevel: String?,
    kotlinSourceLevel: String?,
    outputFile: File,
): List<String> = buildList {
    add("--source-path")
    add(existingSourceDirs.joinToString(File.pathSeparator) { it.absolutePath })

    val classpathFiles = (bootClasspath + dependencyClasspath)
        .filter { it.exists() }
        .sortedBy { it.absolutePath }
    if (classpathFiles.isNotEmpty()) {
        add("--classpath")
        add(classpathFiles.joinToString(File.pathSeparator) { it.absolutePath })
    }

    if (bootClasspath.isEmpty()) {
        val resolvedJdkHome = jdkHome ?: File(System.getProperty("java.home"))
        add("--jdk-home")
        add(resolvedJdkHome.absolutePath)
    }

    javaSourceLevel?.let { level ->
        add("--java-source")
        add(level)
    }

    kotlinSourceLevel?.let { level ->
        add("--kotlin-source")
        add(level)
    }

    add("--format=$signatureFormat")
    add("--api")
    add(outputFile.absolutePath)
}

private fun executeMetalava(
    execOperations: ExecOperations,
    metalavaClasspath: Collection<File>,
    args: List<String>,
) {
    val outputStream = ByteArrayOutputStream()
    var successful = false
    try {
        execOperations.javaexec {
            // IntelliJ core reflects into java.util.ResourceBundle
            it.jvmArgs = listOf("--add-opens", "java.base/java.util=ALL-UNNAMED")
            it.systemProperty("java.awt.headless", "true")
            it.classpath(metalavaClasspath)
            it.mainClass.set("com.android.tools.metalava.Driver")
            it.args = args
            it.standardOutput = outputStream
            it.errorOutput = outputStream
        }
        successful = true
    } finally {
        if (!successful) {
            System.err.println(outputStream.toString(Charsets.UTF_8))
        }
    }
}

private fun buildMetalavaCacheScalarInputs(
    signatureFormat: String,
    useJdkHome: Boolean,
    javaSourceLevel: String?,
    kotlinSourceLevel: String?,
): Map<String, String> = buildMap {
    put("signatureFormat", signatureFormat)
    put("useJdkHome", useJdkHome.toString())
    javaSourceLevel?.let { put("javaSourceLevel", it) }
    kotlinSourceLevel?.let { put("kotlinSourceLevel", it) }
}

private fun buildMetalavaCacheInputTrees(
    sourceDirs: Collection<File>,
    projectDir: File,
    metalavaClasspath: Collection<File>,
    bootClasspath: Collection<File>,
    dependencyClasspath: Collection<File>,
): List<InputTreeSpec> = buildList {
    val sourceNameCounts = HashMap<String, Int>()
    sourceDirs
        .map { dir -> normalizeMetalavaSourcePath(dir, projectDir) to dir }
        .sortedBy { it.first }
        .forEach { (relPath, dir) ->
            val count = sourceNameCounts.merge(relPath, 1, Int::plus)!!
            val normalized = if (count == 1) "source/$relPath" else "source/$relPath#$count"
            add(InputTreeSpec(normalizedPath = normalized, fileOrDirectory = dir))
        }
    addMetalavaClasspathTrees("metalavaClasspath", metalavaClasspath)
    addMetalavaClasspathTrees("bootClasspath", bootClasspath)
    addMetalavaClasspathTrees("dependencyClasspath", dependencyClasspath)
}

private fun normalizeMetalavaSourcePath(dir: File, projectDir: File): String {
    val rel = dir.relativeToOrNull(projectDir)?.invariantSeparatorsPath
    return if (rel != null && !rel.startsWith("..")) {
        rel
    } else {
        dir.name
    }
}

private fun MutableList<InputTreeSpec>.addMetalavaClasspathTrees(
    group: String,
    files: Collection<File>,
) {
    val nameCounts = HashMap<String, Int>()
    files.filter { it.exists() }
        .sortedWith(
            compareBy<File>(
                { it.name },
                { it.parentFile?.name.orEmpty() },
                { it.length() },
            )
        )
        .forEach { file ->
            val count = nameCounts.merge(file.name, 1, Int::plus)!!
            val normalized = if (count == 1) "$group/${file.name}" else "$group/${file.name}#$count"
            add(InputTreeSpec(normalizedPath = normalized, fileOrDirectory = file))
        }
}
