package com.github.nfzsh.intellijrancherplugin

import com.github.nfzsh.intellijrancherplugin.services.TarExtractor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * tar 读写是 Pod 文件上传/下载的核心，出错会直接损坏文件内容，
 * 因此这里对常见路径做覆盖：小文件、恰好整块、跨块、空文件。
 */
class TarExtractorTest {

    @Test
    fun roundTripSmallFile() {
        val content = "hello rancher".toByteArray()
        val tar = TarExtractor.buildSingleFileTar("a.txt", content)
        assertArrayEquals(content, TarExtractor.extractFirstFile(tar))
    }

    @Test
    fun roundTripEmptyFile() {
        val tar = TarExtractor.buildSingleFileTar("empty.txt", ByteArray(0))
        val extracted = TarExtractor.extractFirstFile(tar)
        assertEquals(0, extracted?.size)
    }

    @Test
    fun roundTripExactBlockSize() {
        // 恰好 512 字节，不产生填充，边界最容易写错
        val content = ByteArray(512) { (it % 251).toByte() }
        val tar = TarExtractor.buildSingleFileTar("b.bin", content)
        assertArrayEquals(content, TarExtractor.extractFirstFile(tar))
    }

    @Test
    fun roundTripMultiBlock() {
        // 1500 字节，跨越 3 个块并带填充
        val content = ByteArray(1500) { (it % 253).toByte() }
        val tar = TarExtractor.buildSingleFileTar("c.bin", content)
        assertArrayEquals(content, TarExtractor.extractFirstFile(tar))
    }

    @Test
    fun roundTripBinaryContent() {
        // 包含 NUL 与非 UTF-8 字节，验证不做文本转换
        val content = ByteArray(300) { it.toByte() }
        val tar = TarExtractor.buildSingleFileTar("d.bin", content)
        assertArrayEquals(content, TarExtractor.extractFirstFile(tar))
    }

    @Test
    fun extractReturnsNullOnEmptyArchive() {
        assertNull(TarExtractor.extractFirstFile(ByteArray(0)))
    }

    @Test
    fun extractReturnsNullOnArchiveTruncatedBelowDataEnd() {
        val tar = TarExtractor.buildSingleFileTar("e.txt", "0123456789".toByteArray())
        // 只保留头部与部分数据（数据应结束于 522 字节），数据不完整必须判失败
        assertNull(TarExtractor.extractFirstFile(tar.copyOfRange(0, 515)))
    }

    @Test
    fun generatedTarHasValidChecksum() {
        val tar = TarExtractor.buildSingleFileTar("f.txt", "x".toByteArray())
        // 校验和字段位于 148..155，按「空格口径」重算后应与写入值一致
        val header = tar.copyOfRange(0, 512)
        val stored = octalField(header, 148, 8)
        val copy = header.copyOf()
        for (i in 148 until 156) copy[i] = ' '.code.toByte()
        val computed = copy.sumOf { it.toInt() and 0xFF }
        assertEquals(computed, stored)
    }

    /** 按 tar 约定读取八进制字段：以 NUL 或空格结束，忽略填充 */
    private fun octalField(header: ByteArray, offset: Int, length: Int): Int {
        val text = buildString {
            for (i in offset until offset + length) {
                val c = header[i].toInt() and 0xFF
                if (c == 0 || c == ' '.code) break
                append(c.toChar())
            }
        }
        return text.toInt(8)
    }
}
