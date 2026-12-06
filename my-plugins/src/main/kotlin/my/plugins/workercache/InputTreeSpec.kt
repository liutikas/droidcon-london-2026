package my.plugins.workercache

import java.io.File

data class InputTreeSpec(
    val normalizedPath: String,
    val fileOrDirectory: File,
)
