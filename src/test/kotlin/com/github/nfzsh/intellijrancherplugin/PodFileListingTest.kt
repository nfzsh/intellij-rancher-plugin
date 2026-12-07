package com.github.nfzsh.intellijrancherplugin

import com.github.nfzsh.intellijrancherplugin.services.PodFileListing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 目录列表解析。输入取自真实 Pod（k3s v1.31.1）`find -printf '%y|%s|%f\n'` 的输出。
 */
class PodFileListingTest {

    // 真实 /app 目录输出
    private val realApp = """
        d|4096|config
        d|4096|logs
        f|5655717|agent.tar.gz
        f|199951|ai-telemetry-1.0.2-rc2.jar
        f|24446722|opentelemetry-javaagent-2.27.0.jar
        f|582755717|sds-ai-center-1.0.0-SNAPSHOT.jar
        f|1941|start.sh
        l|7|bin
    """.trimIndent()

    @Test
    fun parsesRealFindOutput() {
        val entries = PodFileListing.parse(realApp)

        // 符号链接被过滤，剩 2 目录 + 5 文件
        assertEquals(7, entries.size)
        assertFalse("符号链接应被过滤", entries.any { it.name == "bin" })
    }

    @Test
    fun directoriesComeBeforeFiles() {
        val entries = PodFileListing.parse(realApp)
        val firstFileIdx = entries.indexOfFirst { !it.isDirectory }
        val lastDirIdx = entries.indexOfLast { it.isDirectory }
        assertTrue("目录应排在文件前面", lastDirIdx < firstFileIdx)
    }

    @Test
    fun parsesSizesCorrectly() {
        val entries = PodFileListing.parse(realApp)
        val jar = entries.first { it.name == "sds-ai-center-1.0.0-SNAPSHOT.jar" }
        assertEquals(582755717L, jar.size)
        assertEquals("555.8 MB", jar.humanSize())
    }

    @Test
    fun hidesDotfilesByDefault() {
        val withDot = realApp + "\nf|100|.dockerenv"
        assertFalse(PodFileListing.parse(withDot).any { it.name == ".dockerenv" })
        assertTrue(PodFileListing.parse(withDot, includeHidden = true).any { it.name == ".dockerenv" })
    }

    @Test
    fun handlesFileNameWithPipe() {
        // 文件名里含分隔符时，前两段之后的所有内容都应视为文件名
        val tricky = "f|1024|weird|name|file.txt"
        val entries = PodFileListing.parse(tricky)
        assertEquals(1, entries.size)
        assertEquals("weird|name|file.txt", entries[0].name)
    }

    @Test
    fun ignoresMalformedLines() {
        val messy = """
            garbage line without separators
            f|100|ok.txt
            d|4096
        """.trimIndent()
        val entries = PodFileListing.parse(messy)
        assertEquals(1, entries.size)
        assertEquals("ok.txt", entries[0].name)
    }

    @Test
    fun humanSizeFormats() {
        assertEquals("512 B", com.github.nfzsh.intellijrancherplugin.services.PodFileEntry("a", false, 512).humanSize())
        assertEquals("1.5 KB", com.github.nfzsh.intellijrancherplugin.services.PodFileEntry("a", false, 1536).humanSize())
        assertEquals("2.0 MB", com.github.nfzsh.intellijrancherplugin.services.PodFileEntry("a", false, 2L * 1024 * 1024).humanSize())
        assertEquals("3.00 GB", com.github.nfzsh.intellijrancherplugin.services.PodFileEntry("a", false, 3L * 1024 * 1024 * 1024).humanSize())
        assertEquals("", com.github.nfzsh.intellijrancherplugin.services.PodFileEntry("d", true, 0).humanSize())
    }

    @Test
    fun normalizesPaths() {
        assertEquals("/app/logs", PodFileListing.normalize("app/logs"))
        assertEquals("/app/logs", PodFileListing.normalize("/app//logs/"))
        assertEquals("/app", PodFileListing.normalize("/app/logs/.."))
        assertEquals("/", PodFileListing.normalize("/../.."))
        assertEquals("/etc", PodFileListing.normalize("/app/../etc"))
    }

    @Test
    fun navigatesDirectories() {
        assertEquals("/app/logs", PodFileListing.child("/app", "logs"))
        assertEquals("/app/logs", PodFileListing.child("/", "app").let { PodFileListing.child(it, "logs") })
        assertEquals("/app", PodFileListing.parent("/app/logs"))
        assertEquals("/", PodFileListing.parent("/app"))
        assertEquals("/", PodFileListing.parent("/"))
    }
}
