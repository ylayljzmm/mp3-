package com.suisheng.player.util

/**
 * 极简二维码编码器（字节模式 / 纠错等级 M / 版本 1–10）。
 *
 * ## 为什么自己写
 *
 * 6.1 的扫码登录需要把登录链接画成二维码，但工程约定「零新增依赖」，而且这个功能
 * 只用得到字节模式 + 一个纠错等级 + ≤213 字节的内容（登录链接约 72 字节，落在版本 5）。
 * 自己实现一份规格内的子集，比引一个几千行的库更可控，也更容易用单测钉住。
 *
 * ## 规格对照（ISO/IEC 18004）
 *
 * - 数据编码：字节模式（`0100`），版本 1–9 用 8 位长度，版本 10 用 16 位长度；
 *   末尾补 4 位终止符并按字节对齐，剩余码字用 `0xEC / 0x11` 交替填充；
 * - 纠错：GF(256)（本原多项式 `0x11D`）上的 Reed–Solomon，按版本分块；
 * - 摆放：从右下角开始的两列蛇形（跳过第 6 列时序线）；
 * - 掩码：8 种标准掩码，按 4 条罚分规则取最小（并列取编号小的）；
 * - 功能图形：定位图形、分隔符、时序线、校正图形、格式信息（`0x537`）、
 *   版本信息（版本 ≥7，`0x1F25`）。
 *
 * ## 正确性证据
 *
 * `QrEncoderTest` 里钉了两组与独立实现（在线二维码服务生成的图片逐模块解码）
 * 完全一致的参考矩阵：一组版本 5（登录链接实际长度）、一组版本 8（覆盖版本信息）。
 * 改这里任何一步（分块、交织、掩码、格式位）都会让那两组断言立刻变红。
 *
 * **不改内容只换掩码也是合法二维码**：格式信息里写着用的是哪个掩码，扫码器只读它。
 */
object QrEncoder {

    /** 编码结果：`modules[y][x] == true` 表示深色模块（不含四周静区）。 */
    class QrMatrix(val version: Int, val size: Int, val modules: Array<BooleanArray>)

    /** 超过版本 10 的容量（213 字节）时不支持，返回 null。 */
    private const val MAX_VERSION = 10

    /** 纠错等级 M：每块纠错码字数，下标即版本号。 */
    private val ECC_PER_BLOCK = intArrayOf(0, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26)

    /** 纠错等级 M：各块 (块数, 每块数据码字数)，下标即版本号。 */
    private val BLOCKS: Array<List<Pair<Int, Int>>> = arrayOf(
        emptyList(),
        listOf(1 to 16),
        listOf(1 to 28),
        listOf(1 to 44),
        listOf(2 to 32),
        listOf(2 to 43),
        listOf(4 to 27),
        listOf(4 to 31),
        listOf(2 to 38, 2 to 39),
        listOf(3 to 36, 2 to 37),
        listOf(4 to 43, 1 to 44),
    )

    /** 校正图形中心坐标（行列共用同一组），下标即版本号。 */
    private val ALIGN: Array<IntArray> = arrayOf(
        intArrayOf(),
        intArrayOf(),
        intArrayOf(6, 18),
        intArrayOf(6, 22),
        intArrayOf(6, 26),
        intArrayOf(6, 30),
        intArrayOf(6, 34),
        intArrayOf(6, 22, 38),
        intArrayOf(6, 24, 42),
        intArrayOf(6, 26, 46),
        intArrayOf(6, 28, 50),
    )

    /** 纠错等级 M 的格式位（2 位）。 */
    private const val ECL_FORMAT_M = 0b00

    private val EXP = IntArray(512)
    private val LOG = IntArray(256)

    init {
        var v = 1
        for (i in 0 until 255) {
            EXP[i] = v
            LOG[v] = i
            v = v shl 1
            if (v and 0x100 != 0) v = v xor 0x11D
        }
        for (i in 255 until 512) EXP[i] = EXP[i - 255]
    }

    private fun gfMul(a: Int, b: Int): Int =
        if (a == 0 || b == 0) 0 else EXP[LOG[a] + LOG[b]]

    /** RS 生成多项式（按次数从高到低？——这里沿用「除法的余数寄存器」顺序，与 remainder 配套）。 */
    private fun rsDivisor(degree: Int): IntArray {
        val result = IntArray(degree)
        result[degree - 1] = 1
        var root = 1
        repeat(degree) {
            for (j in 0 until degree) {
                result[j] = gfMul(result[j], root)
                if (j + 1 < degree) result[j] = result[j] xor result[j + 1]
            }
            root = gfMul(root, 0x02)
        }
        return result
    }

    private fun rsRemainder(data: IntArray, divisor: IntArray): IntArray {
        val result = IntArray(divisor.size)
        for (b in data) {
            val factor = b xor result[0]
            for (i in 0 until result.size - 1) result[i] = result[i + 1]
            result[result.size - 1] = 0
            for (i in divisor.indices) result[i] = result[i] xor gfMul(divisor[i], factor)
        }
        return result
    }

    private fun dataCapacityBytes(version: Int): Int {
        val totalData = BLOCKS[version].sumOf { it.first * it.second }
        val countBits = if (version <= 9) 8 else 16
        return (totalData * 8 - 4 - countBits) / 8
    }

    private fun chooseVersion(payloadSize: Int): Int? {
        for (v in 1..MAX_VERSION) {
            if (dataCapacityBytes(v) >= payloadSize) return v
        }
        return null
    }

    /**
     * 把 [text] 编码成二维码矩阵；内容为 UTF-8 字节。
     *
     * @param forcedMask 仅测试/校验用：强制使用某个掩码（0–7）；正常调用传 null 由罚分自动选
     */
    internal fun encode(text: String, forcedMask: Int? = null): QrMatrix? {
        val raw = text.toByteArray(Charsets.UTF_8)
        val payload = IntArray(raw.size) { raw[it].toInt() and 0xFF }
        val version = chooseVersion(payload.size) ?: return null
        val codewords = buildCodewords(payload, version)

        val mask = forcedMask ?: run {
            var best = 0
            var bestScore = Int.MAX_VALUE
            for (m in 0..7) {
                val candidate = buildMatrix(version, codewords, m)
                val score = penalty(candidate)
                if (score < bestScore) {
                    bestScore = score
                    best = m
                }
            }
            best
        }
        return buildMatrix(version, codewords, mask)
    }

    // ------------------------------------------------------------------ 码字

    private fun buildCodewords(payload: IntArray, version: Int): IntArray {
        val bits = ArrayList<Int>(512)
        fun appendBits(value: Int, length: Int) {
            for (i in length - 1 downTo 0) bits.add((value ushr i) and 1)
        }
        appendBits(0b0100, 4)
        appendBits(payload.size, if (version <= 9) 8 else 16)
        for (b in payload) appendBits(b, 8)

        val totalData = BLOCKS[version].sumOf { it.first * it.second }
        val capacityBits = totalData * 8
        appendBits(0, minOf(4, capacityBits - bits.size))
        while (bits.size % 8 != 0) bits.add(0)

        val data = ArrayList<Int>(totalData)
        var i = 0
        while (i < bits.size) {
            var b = 0
            for (j in 0 until 8) b = (b shl 1) or bits[i + j]
            data.add(b)
            i += 8
        }
        var pad = 0xEC
        while (data.size < totalData) {
            data.add(pad)
            pad = pad xor (0xEC xor 0x11)
        }

        val eccLen = ECC_PER_BLOCK[version]
        val divisor = rsDivisor(eccLen)
        val dataBlocks = ArrayList<IntArray>()
        val eccBlocks = ArrayList<IntArray>()
        var offset = 0
        for ((count, dc) in BLOCKS[version]) {
            repeat(count) {
                val block = data.subList(offset, offset + dc).toIntArray()
                offset += dc
                dataBlocks.add(block)
                eccBlocks.add(rsRemainder(block, divisor))
            }
        }
        val out = ArrayList<Int>(totalData + eccLen * dataBlocks.size)
        val maxDc = dataBlocks.maxOf { it.size }
        for (k in 0 until maxDc) {
            for (block in dataBlocks) if (k < block.size) out.add(block[k])
        }
        for (k in 0 until eccLen) {
            for (block in eccBlocks) out.add(block[k])
        }
        return out.toIntArray()
    }

    // ------------------------------------------------------------------ 矩阵

    private class Canvas(val version: Int) {
        val size: Int = version * 4 + 17
        val dark: Array<BooleanArray> = Array(size) { BooleanArray(size) }
        val fn: Array<BooleanArray> = Array(size) { BooleanArray(size) }

        /** x 为列、y 为行。 */
        fun setFn(x: Int, y: Int, value: Boolean) {
            dark[y][x] = value
            fn[y][x] = true
        }
    }

    private fun buildMatrix(version: Int, codewords: IntArray, mask: Int): QrMatrix {
        val c = Canvas(version)
        drawFunctionPatterns(c)
        placeCodewords(c, codewords)
        applyMask(c, mask)
        drawFormat(c, mask)
        return QrMatrix(version, c.size, c.dark)
    }

    private fun drawFunctionPatterns(c: Canvas) {
        val size = c.size
        fun finder(cx: Int, cy: Int) {
            for (dy in -4..4) {
                for (dx in -4..4) {
                    val x = cx + dx
                    val y = cy + dy
                    if (x !in 0 until size || y !in 0 until size) continue
                    val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                    c.setFn(x, y, dist != 2 && dist != 4)
                }
            }
        }
        finder(3, 3)
        finder(size - 4, 3)
        finder(3, size - 4)

        for (i in 0 until size) {
            if (!c.fn[6][i]) c.setFn(i, 6, i % 2 == 0)
            if (!c.fn[i][6]) c.setFn(6, i, i % 2 == 0)
        }

        val pos = ALIGN[c.version]
        for (cy in pos) {
            for (cx in pos) {
                val overlapsFinder = (cx == 6 && cy == 6) ||
                    (cx == 6 && cy == size - 7) ||
                    (cx == size - 7 && cy == 6)
                if (overlapsFinder) continue
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        c.setFn(cx + dx, cy + dy, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1)
                    }
                }
            }
        }
        drawFormat(c, 0)
        drawVersion(c)
    }

    private fun drawFormat(c: Canvas, mask: Int) {
        val data = (ECL_FORMAT_M shl 3) or mask
        var rem = data
        repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
        val bits = ((data shl 10) or rem) xor 0x5412
        val size = c.size
        // 第一份：左上角
        for (i in 0..5) c.setFn(8, i, ((bits ushr i) and 1) != 0)
        c.setFn(8, 7, ((bits ushr 6) and 1) != 0)
        c.setFn(8, 8, ((bits ushr 7) and 1) != 0)
        c.setFn(7, 8, ((bits ushr 8) and 1) != 0)
        for (i in 9..14) c.setFn(14 - i, 8, ((bits ushr i) and 1) != 0)
        // 第二份：右上 + 左下
        for (i in 0..7) c.setFn(size - 1 - i, 8, ((bits ushr i) and 1) != 0)
        for (i in 8..14) c.setFn(8, size - 15 + i, ((bits ushr i) and 1) != 0)
        c.setFn(8, size - 8, true)
    }

    private fun drawVersion(c: Canvas) {
        val version = c.version
        if (version < 7) return
        var rem = version
        repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
        val bits = (version shl 12) or rem
        val size = c.size
        for (i in 0 until 18) {
            val bit = ((bits ushr i) and 1) != 0
            val a = size - 11 + i % 3
            val b = i / 3
            c.setFn(a, b, bit)
            c.setFn(b, a, bit)
        }
    }

    private fun placeCodewords(c: Canvas, codewords: IntArray) {
        val size = c.size
        val totalBits = codewords.size * 8
        var bitIndex = 0
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until size) {
                for (j in 0..1) {
                    val x = right - j
                    val upward = ((right + 1) and 2) == 0
                    val y = if (upward) size - 1 - vert else vert
                    if (!c.fn[y][x] && bitIndex < totalBits) {
                        val bit = (codewords[bitIndex ushr 3] ushr (7 - (bitIndex and 7))) and 1
                        c.dark[y][x] = bit != 0
                        bitIndex++
                    }
                }
            }
            right -= 2
        }
    }

    private fun maskApplies(mask: Int, x: Int, y: Int): Boolean = when (mask) {
        0 -> (x + y) % 2 == 0
        1 -> y % 2 == 0
        2 -> x % 3 == 0
        3 -> (x + y) % 3 == 0
        4 -> (x / 3 + y / 2) % 2 == 0
        5 -> (x * y) % 2 + (x * y) % 3 == 0
        6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
        else -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
    }

    private fun applyMask(c: Canvas, mask: Int) {
        for (y in 0 until c.size) {
            for (x in 0 until c.size) {
                if (!c.fn[y][x] && maskApplies(mask, x, y)) c.dark[y][x] = !c.dark[y][x]
            }
        }
    }

    // ------------------------------------------------------------------ 罚分

    private fun penalty(matrix: QrMatrix): Int {
        val size = matrix.size
        val mod = matrix.modules
        var score = 0

        // 规则 1：行 / 列中连续 ≥5 个同色模块
        for (y in 0 until size) {
            var run = 1
            for (x in 1 until size) {
                if (mod[y][x] == mod[y][x - 1]) run++ else {
                    if (run >= 5) score += 3 + (run - 5)
                    run = 1
                }
            }
            if (run >= 5) score += 3 + (run - 5)
        }
        for (x in 0 until size) {
            var run = 1
            for (y in 1 until size) {
                if (mod[y][x] == mod[y - 1][x]) run++ else {
                    if (run >= 5) score += 3 + (run - 5)
                    run = 1
                }
            }
            if (run >= 5) score += 3 + (run - 5)
        }

        // 规则 2：2×2 同色块
        for (y in 0 until size - 1) {
            for (x in 0 until size - 1) {
                val c = mod[y][x]
                if (c == mod[y][x + 1] && c == mod[y + 1][x] && c == mod[y + 1][x + 1]) score += 3
            }
        }

        // 规则 3：类似定位图形的 1:1:3:1:1 组合（两侧带 4 个浅色）
        val pat1 = booleanArrayOf(true, false, true, true, true, false, true, false, false, false, false)
        val pat2 = booleanArrayOf(false, false, false, false, true, false, true, true, true, false, true)
        fun matches(seg: (Int) -> Boolean): Boolean {
            var m1 = true
            var m2 = true
            for (k in 0 until 11) {
                val v = seg(k)
                if (v != pat1[k]) m1 = false
                if (v != pat2[k]) m2 = false
                if (!m1 && !m2) return false
            }
            return true
        }
        for (y in 0 until size) {
            for (x in 0 until size - 10) {
                if (matches { mod[y][x + it] }) score += 40
            }
        }
        for (x in 0 until size) {
            for (y in 0 until size - 10) {
                if (matches { mod[y + it][x] }) score += 40
            }
        }

        // 规则 4：深色模块占比偏离 50%
        var dark = 0
        for (y in 0 until size) for (x in 0 until size) if (mod[y][x]) dark++
        val total = size * size
        val percent = dark * 100 / total
        score += (kotlin.math.abs(percent - 50) / 5) * 10
        return score
    }
}
