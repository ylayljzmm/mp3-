package com.suisheng.player.playback

/**
 * 「点某一句歌词 → 播放器该跳到哪」的纯换算。
 *
 * 抽出来的理由：这个式子里有四个偏移量（行起点、文件内偏移、用户偏移、保护量），
 * 符号写反一个的表现是「点了这句却从上一句开始唱」，只有单测能钉住。
 *
 * 符号约定与整条歌词链一致：`fileOffsetMs` / `userOffsetMs` **正 = 歌词提前**，
 * 所以要让「歌词时间 == 播放时间」需要把目标往回挪，即两者都是**减**。
 */
object LyricSeekMath {

    /**
     * 保护量上限（毫秒）。
     *
     * 播放器 seek 之后行归属是「`>= 行起点` 即算这一行」，如果目标正好落在行起点上，
     * 一次 seek 的取整或进度回读抖动就可能让当前行仍是上一句，用户看到的是「点了没反应」。
     * 往前多给一点（而不是少给）才能保证该行立刻成为当前行。
     */
    const val GUARD_MS = 20L

    /**
     * 点某一句 → 播放器原始进度目标。
     *
     * 目标 = 行起点 − 文件偏移 − 用户偏移 + 保护量；钳 `[0, durationMs]`
     * （时长未知只钳下界）。保护量取 `min(20ms, 行时长/2)`：既保证
     * `target + file + user ≥ 行起点`（该行立刻成为当前行），又不会越过行尾
     * （极短行不会被推到下一句）。
     */
    fun targetForLine(
        lineStartMs: Long,
        lineEndMs: Long,
        fileOffsetMs: Long,
        userOffsetMs: Long,
        durationMs: Long,
    ): Long {
        val guard = if (lineEndMs > lineStartMs) minOf(GUARD_MS, (lineEndMs - lineStartMs) / 2) else GUARD_MS
        val raw = (lineStartMs - fileOffsetMs - userOffsetMs + guard).coerceAtLeast(0L)
        return if (durationMs > 0L) raw.coerceAtMost(durationMs) else raw
    }
}
