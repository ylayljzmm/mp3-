package com.suisheng.player.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 二维码编码器的正确性证据。
 *
 * `src/test/resources/qr_vectors.txt` 里是两组参考矩阵：用独立实现生成的二维码图片
 * 逐像素解码得到（见文件头的 `# text=` / `# size=` / `# mask=`）。这里断言自研编码器
 * 在**同一个掩码**下得到的矩阵与参考矩阵逐模块相等 —— 分块、交织、RS 纠错、功能图形、
 * 格式位、摆放顺序任何一处写错都会立刻失败。
 *
 * 说明：只对参考向量的掩码做一致性断言，不要求「自动选掩码」与参考实现选得一样 ——
 * 掩码是二维码里可以合法不同的部分（格式信息里写着用的是哪个），扫码器只认格式位。
 */
class QrEncoderTest {

    private data class Vector(
        val text: String,
        val size: Int,
        val mask: Int,
        val rows: List<String>,
    )

    private fun loadVectors(): List<Vector> {
        val stream = javaClass.classLoader?.getResourceAsStream("qr_vectors.txt")
            ?: error("测试资源 qr_vectors.txt 缺失")
        val lines = stream.bufferedReader(Charsets.UTF_8).use { it.readLines() }
        val out = ArrayList<Vector>()
        var text: String? = null
        var size = 0
        var mask = 0
        val rows = ArrayList<String>()
        fun flush() {
            val current = text
            if (current != null && rows.isNotEmpty()) {
                out.add(Vector(current, size, mask, rows.toList()))
            }
            rows.clear()
            text = null
        }
        for (raw in lines) {
            val line = raw.trim()
            when {
                line.isEmpty() -> {}
                line.startsWith("# text=") -> {
                    flush()
                    text = line.removePrefix("# text=")
                }
                line.startsWith("# size=") -> {
                    val parts = line.removePrefix("# size=").split(" ")
                    size = parts[0].toInt()
                    mask = parts.firstOrNull { it.startsWith("mask=") }
                        ?.substringAfter("=")?.toInt() ?: 0
                }
                line.startsWith("#") -> {}
                else -> rows.add(line)
            }
        }
        flush()
        return out
    }

    @Test
    fun `参考矩阵逐模块一致`() {
        val vectors = loadVectors()
        assertTrue("应加载到至少 2 组参考向量", vectors.size >= 2)
        for (vector in vectors) {
            val matrix = QrEncoder.encode(vector.text, forcedMask = vector.mask)
            assertNotNull("应能编码：${vector.text}", matrix)
            matrix!!
            assertEquals("尺寸应与参考一致", vector.size, matrix.size)
            assertEquals("尺寸公式 size = version*4+17", vector.size, matrix.version * 4 + 17)
            var mismatches = 0
            val firstMismatch = StringBuilder()
            for (y in 0 until vector.size) {
                for (x in 0 until vector.size) {
                    val expected = vector.rows[y][x] == '1'
                    val actual = matrix.modules[y][x]
                    if (expected != actual) {
                        mismatches++
                        if (firstMismatch.isEmpty()) {
                            firstMismatch.append("首个不一致 ($x,$y) 期望=$expected 实际=$actual")
                        }
                    }
                }
            }
            assertEquals("与参考矩阵应逐模块一致（${firstMismatch}）", 0, mismatches)
        }
    }

    @Test
    fun `自动选掩码也能产出合法矩阵`() {
        val text = "https://music.163.com/login?codekey=b119bdbf-54ad-4fd9-83d7-7ee10e8d14f1"
        val first = QrEncoder.encode(text)
        val second = QrEncoder.encode(text)
        assertNotNull(first)
        first!!
        second!!
        assertEquals(37, first.size)
        assertEquals(5, first.version)
        // 两次调用结果必须一致（纯函数）
        for (y in 0 until first.size) {
            for (x in 0 until first.size) {
                assertEquals(first.modules[y][x], second.modules[y][x])
            }
        }
    }

    @Test
    fun `短内容落在版本 1`() {
        val matrix = QrEncoder.encode("hi")
        assertNotNull(matrix)
        assertEquals(1, matrix!!.version)
        assertEquals(21, matrix.size)
    }

    @Test
    fun `容量上界 213 字节可编码、214 字节返回 null`() {
        assertNotNull("版本 10 M 级容量正好 213 字节", QrEncoder.encode("a".repeat(213)))
        assertNull("超出容量应返回 null 而不是抛异常", QrEncoder.encode("a".repeat(214)))
    }

    @Test
    fun `中文按 UTF-8 字节计容量`() {
        // 每个汉字 3 字节：71 个 = 213 字节（上限），72 个 = 216 字节（超限）
        assertNotNull(QrEncoder.encode("汉".repeat(71)))
        assertNull(QrEncoder.encode("汉".repeat(72)))
    }
}
