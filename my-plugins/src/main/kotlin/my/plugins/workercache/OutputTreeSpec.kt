package my.plugins.workercache

import java.io.File
import org.gradle.internal.file.TreeType

data class OutputTreeSpec(
    val name: String,
    val type: TreeType,
    val root: File,
)
