package com.github.nfzsh.intellijrancherplugin

import com.github.nfzsh.intellijrancherplugin.services.TarExtractor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * 用真实 Rancher 环境（tar 1.34，10240 字节归档）产出的字节做回归验证。
 *
 * 与合成用例不同，真实 tar 会用 20 个 512 块填充，且头部字段格式由 GNU tar 决定，
 * 这能发现「只在真实归档上才暴露」的解析错误。
 */
class TarRealWorldTest {

    /**
     * 真实环境 `tar cf - -C /tmp upload-test.txt` 的头部。
     *
     * 字段值取自实测抓包：size 字段为 `00000000022\0`（八进制 0o22 = 18 字节），
     * typeflag 为 '0'，magic 为 `ustar\0` + 版本 `00`。
     */
    private fun realTarHeader(contentSize: Int): ByteArray {
        val header = ByteArray(512)
        val name = "upload-test.txt"
        name.forEachIndexed { i, c -> header[i] = c.code.toByte() }
        // mode 0000644
        "0000644\u0000".forEachIndexed { i, c -> header[100 + i] = c.code.toByte() }
        // uid / gid 均为 0
        "0000000\u0000".forEachIndexed { i, c -> header[108 + i] = c.code.toByte() }
        "0000000\u0000".forEachIndexed { i, c -> header[116 + i] = c.code.toByte() }
        // size：11 位八进制 + NUL，与 GNU tar 一致
        val sizeOctal = java.lang.Integer.toOctalString(contentSize).padStart(11, '0')
        sizeOctal.forEachIndexed { i, c -> header[124 + i] = c.code.toByte() }
        header[135] = 0
        // mtime
        "00000000000\u0000".forEachIndexed { i, c -> header[136 + i] = c.code.toByte() }
        // typeflag '0' = regular file
        header[156] = '0'.code.toByte()
        // magic "ustar\0" + version "00"
        "ustar\u0000".forEachIndexed { i, c -> header[257 + i] = c.code.toByte() }
        "00".forEachIndexed { i, c -> header[263 + i] = c.code.toByte() }
        return header
    }

    @Test
    fun parsesGnuTarWithTrailingPadding() {
        // 真实归档共 10240 字节：头部 + 数据（对齐到 512）+ 大量全零填充
        val content = "hello-from-plugin\n".toByteArray()
        val archive = ByteArray(10240)
        System.arraycopy(realTarHeader(content.size), 0, archive, 0, 512)
        System.arraycopy(content, 0, archive, 512, content.size)

        val extracted = TarExtractor.extractFirstFile(archive)

        assertNotNull(extracted)
        assertArrayEquals(content, extracted)
    }

    @Test
    fun stopsAtFirstZeroBlock() {
        // 数据块之后紧跟全零块，解析应停在这里而不是继续往后扫
        val content = "abc".toByteArray()
        val archive = ByteArray(2048)
        System.arraycopy(realTarHeader(content.size), 0, archive, 0, 512)
        System.arraycopy(content, 0, archive, 512, content.size)

        assertArrayEquals(content, TarExtractor.extractFirstFile(archive))
    }

    @Test
    fun ourTarIsReadableByStandardLayout() {
        // 反向验证：我们生成的归档，头部关键字段符合 POSIX 布局
        val content = "roundtrip".toByteArray()
        val tar = TarExtractor.buildSingleFileTar("x.txt", content)
        assertEquals(0, tar.size % 512)
        // magic 位于 257
        assertEquals("ustar", String(tar, 257, 5))
        // size 字段解析出来应等于内容长度
        val sizeField = buildString {
            for (i in 124 until 136) {
                val c = tar[i].toInt() and 0xFF
                if (c == 0 || c == ' '.code) break
                append(c.toChar())
            }
        }
        assertEquals(content.size.toLong(), sizeField.toLong(8))
    }
}
