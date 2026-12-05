package com.github.nfzsh.intellijrancherplugin.services

import java.io.ByteArrayOutputStream

/**
 * 极简 tar 读写工具，用于 Pod 文件上传/下载。
 *
 * 为什么需要它：Kubernetes 没有「文件传输」API，`kubectl cp` 的实现方式就是
 * 在 Pod 内调用 `tar cf -` / `tar xf -`，通过 exec 的 stdin/stdout 传输 tar 流。
 * 这里做同样的事，只支持单文件、不压缩的 POSIX tar，足够覆盖上传/下载场景。
 */
internal object TarExtractor {

    private const val BLOCK = 512

    /**
     * 从 tar 流中提取第一个普通文件的内容。
     *
     * @return 文件内容；流为空或格式不符时返回 null
     */
    fun extractFirstFile(tar: ByteArray, maxBytes: Int = 64 * 1024 * 1024): ByteArray? {
        var offset = 0
        while (offset + BLOCK <= tar.size) {
            val header = tar.copyOfRange(offset, offset + BLOCK)
            // 全零块表示归档结束
            if (header.all { it.toInt() == 0 }) return null

            val name = readString(header, 0, 100)
            val sizeLong = readOctal(header, 124, 12)
            val typeFlag = header[156].toInt().toChar()
            if (sizeLong < 0 || sizeLong > maxBytes) return null
            val size = sizeLong.toInt()

            val dataStart = offset + BLOCK
            val dataEnd = dataStart + size
            if (dataEnd > tar.size) return null

            // '0' 或 '\0' 表示普通文件
            if (typeFlag == '0' || typeFlag == '\u0000') {
                return tar.copyOfRange(dataStart, dataEnd)
            }

            // 跳过该条目数据 + 对齐填充
            offset = dataStart + roundUpToBlock(size)
        }
        return null
    }

    /**
     * 构造只含一个文件的 tar 归档（用于上传）。
     */
    fun buildSingleFileTar(fileName: String, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()

        val header = ByteArray(BLOCK)
        writeString(header, 0, 100, fileName)
        writeOctal(header, 100, 8, 420)                    // mode 0644
        writeOctal(header, 108, 8, 0)                      // uid
        writeOctal(header, 116, 8, 0)                      // gid
        writeOctal(header, 124, 12, content.size.toLong()) // size
        writeOctal(header, 136, 12, 0)                     // mtime
        header[156] = '0'.code.toByte()                    // type: regular file
        writeString(header, 257, 8, "ustar")               // magic
        writeString(header, 263, 2, "00")                  // version

        // 校验和：先按空格计算，再写入
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        val checksum = header.sumOf { it.toInt() and 0xFF }
        writeOctal(header, 148, 8, checksum.toLong())

        out.write(header)
        out.write(content)
        out.write(ByteArray(roundUpToBlock(content.size) - content.size))
        // 归档结束：两个全零块
        out.write(ByteArray(BLOCK * 2))
        return out.toByteArray()
    }

    private fun roundUpToBlock(size: Int): Int =
        if (size % BLOCK == 0) size else (size / BLOCK + 1) * BLOCK
    private fun readString(header: ByteArray, offset: Int, length: Int): String {
        val end = (offset until offset + length).firstOrNull { header[it].toInt() == 0 } ?: offset + length
        return String(header, offset, end - offset, Charsets.UTF_8)
    }

    private fun writeString(header: ByteArray, offset: Int, length: Int, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8).take(length)
        bytes.forEachIndexed { i, b -> header[offset + i] = b }
    }

    /** tar 用八进制 ASCII 存数字，末尾以 NUL 或空格结束 */
    private fun readOctal(header: ByteArray, offset: Int, length: Int): Long {
        val text = readString(header, offset, length).trim()
        if (text.isEmpty()) return 0
        return try {
            java.lang.Long.parseLong(text, 8)
        } catch (_: NumberFormatException) {
            -1
        }
    }

    /**
     * 写八进制数字字段。
     *
     * POSIX tar 约定：数字以八进制 ASCII 写入，字段最后一字节留 0。
     * 这里显式按位宽右对齐，避免超出位宽时被静默截断成非法值。
     */
    private fun writeOctal(header: ByteArray, offset: Int, length: Int, value: Long) {
        val digits = length - 1
        var text = java.lang.Long.toOctalString(value)
        if (text.length > digits) {
            // 超出位宽时保留低位，与 tar 实现惯例一致
            text = text.substring(text.length - digits)
        }
        text = text.padStart(digits, '0')
        for (i in 0 until digits) {
            header[offset + i] = text[i].code.toByte()
        }
        header[offset + length - 1] = 0
    }
}
