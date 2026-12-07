package com.github.nfzsh.intellijrancherplugin.services

/**
 * Pod 内目录列表的模型与解析。
 *
 * 为什么用 `find -printf` 而不是 `ls -l`：
 * - 结构化输出用分隔符切分，不受文件名含空格、日期列宽变化影响
 * - 符号链接、设备文件等有明确类型标记
 * - `ls -l` 的日期列有单/双空格差异，解析极易出错
 */
data class PodFileEntry(
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val isSymlink: Boolean = false
) {
    /** 可读的大小展示 */
    fun humanSize(): String = when {
        isDirectory -> ""
        size < 1024 -> "$size B"
        size < 1024 * 1024 -> String.format("%.1f KB", size / 1024.0)
        size < 1024L * 1024 * 1024 -> String.format("%.1f MB", size / (1024.0 * 1024))
        else -> String.format("%.2f GB", size / (1024.0 * 1024 * 1024))
    }
}

object PodFileListing {

    /**
     * 生成列目录命令。
     *
     * `%y` 类型（d=目录 f=文件 l=链接）、`%s` 字节大小、`%f` 文件名。
     * 用 `|` 分隔后按字段截取，文件名里即使有 `|` 也只会落在最后一个字段，
     * 因此解析时取「前两个分隔符」之后的全部内容作为文件名。
     */
    fun buildListCommand(path: String): List<String> = listOf(
        "find", path, "-maxdepth", "1", "-mindepth", "1", "-printf", "%y|%s|%f\\n"
    )

    /**
     * 解析 `find -printf '%y|%s|%f\n'` 的输出。
     *
     * 只保留目录与普通文件，隐藏文件和符号链接默认过滤：
     * 符号链接列出来点进去也没有意义（在 Pod 里跟随后可能指到镜像外）。
     */
    fun parse(output: String, includeHidden: Boolean = false): List<PodFileEntry> {
        return output.lineSequence()
            .mapNotNull { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty()) return@mapNotNull null
                // 文件名可能含 '|'，所以只切前两段
                val first = trimmed.indexOf('|')
                if (first < 0) return@mapNotNull null
                val second = trimmed.indexOf('|', first + 1)
                if (second < 0) return@mapNotNull null

                val type = trimmed.substring(0, first)
                val size = trimmed.substring(first + 1, second).toLongOrNull() ?: 0L
                val name = trimmed.substring(second + 1)
                if (name.isEmpty() || name == "." || name == "..") return@mapNotNull null
                if (!includeHidden && name.startsWith(".")) return@mapNotNull null

                val isDir = type == "d"
                val isLink = type == "l"
                // 只展示目录与普通文件；链接与特殊文件跳过
                if (!isDir && type != "f") return@mapNotNull null

                PodFileEntry(name, isDir, if (isDir) 0L else size, isLink)
            }
            .sortedWith(compareByDescending<PodFileEntry> { it.isDirectory }.thenBy { it.name })
            .toList()
    }

    /** 规范化路径，处理 `..` 与多余斜杠，保证以 `/` 开头 */
    fun normalize(path: String): String {
        val absolute = if (path.startsWith("/")) path else "/$path"
        val parts = java.util.ArrayDeque<String>()
        absolute.split('/').forEach { seg ->
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(seg)
            }
        }
        return "/" + parts.joinToString("/")
    }

    /** 进入子目录 */
    fun child(currentPath: String, child: String): String =
        normalize(if (currentPath.endsWith("/")) currentPath + child else "$currentPath/$child")

    /** 上一级 */
    fun parent(path: String): String {
        val normalized = normalize(path)
        if (normalized == "/") return "/"
        val idx = normalized.lastIndexOf('/')
        return if (idx <= 0) "/" else normalized.substring(0, idx)
    }
}
