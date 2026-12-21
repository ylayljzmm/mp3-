package com.suisheng.player.data.music

import com.suisheng.player.model.Song
import com.suisheng.player.util.MediaPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 多平台搜索结果合并（跨平台去重 + 展示顺序）。 */
class MultiSourceMergeTest {

    private fun song(source: String, trackId: String, title: String, artist: String, durationMs: Long = 0L): Song =
        MediaPath.songFromOnlineSearch(
            source = source,
            trackId = trackId,
            title = title,
            artist = artist,
            album = "",
            picId = null,
            durationMs = durationMs,
        )

    @Test
    fun `按注册表顺序拼接`() {
        val merged = MultiSourceMerge.merge(
            mapOf(
                MusicSources.KUWO to listOf(song(MusicSources.KUWO, "1", "夜曲", "周杰伦")),
                MusicSources.NETEASE to listOf(song(MusicSources.NETEASE, "2", "晴天", "周杰伦")),
            )
        )
        assertEquals(listOf("晴天", "夜曲"), merged.map { it.title })
    }

    @Test
    fun `同名同歌手同时长跨平台只留先出现的`() {
        val netease = song(MusicSources.NETEASE, "100", "晴天", "周杰伦", 269_000L)
        val kuwo = song(MusicSources.KUWO, "200", "晴天", "周杰伦", 270_500L)
        val merged = MultiSourceMerge.merge(
            mapOf(
                MusicSources.NETEASE to listOf(netease),
                MusicSources.KUWO to listOf(kuwo),
            )
        )
        assertEquals(1, merged.size)
        assertEquals(MusicSources.NETEASE, MediaPath.parseOnline(merged[0].path)?.source)
    }

    @Test
    fun `时长相差超过 3 秒不视为同一首`() {
        val a = song(MusicSources.NETEASE, "100", "晴天", "周杰伦", 269_000L)
        val b = song(MusicSources.KUWO, "200", "晴天", "周杰伦", 290_000L)
        val merged = MultiSourceMerge.merge(
            mapOf(
                MusicSources.NETEASE to listOf(a),
                MusicSources.KUWO to listOf(b),
            )
        )
        assertEquals(2, merged.size)
    }

    @Test
    fun `任一方时长未知时按标题加歌手去重`() {
        val a = song(MusicSources.NETEASE, "100", "晴天", "周杰伦", 0L)
        val b = song(MusicSources.KUWO, "200", "晴天", "周杰伦", 265_000L)
        val merged = MultiSourceMerge.merge(
            mapOf(
                MusicSources.NETEASE to listOf(a),
                MusicSources.KUWO to listOf(b),
            )
        )
        assertEquals(1, merged.size)
    }

    @Test
    fun `不同歌手或不同标题不合并`() {
        val merged = MultiSourceMerge.merge(
            mapOf(
                MusicSources.NETEASE to listOf(
                    song(MusicSources.NETEASE, "1", "晴天", "周杰伦"),
                    song(MusicSources.NETEASE, "2", "晴天", "翻唱歌手"),
                ),
                MusicSources.KUWO to listOf(
                    song(MusicSources.KUWO, "3", "晴天娃娃", "周杰伦"),
                ),
            )
        )
        assertEquals(3, merged.size)
    }

    @Test
    fun `多位歌手的首位相同时视为同一首`() {
        val a = song(MusicSources.NETEASE, "1", "珊瑚海", "周杰伦/Lara梁心颐", 260_000L)
        val b = song(MusicSources.KUWO, "2", "珊瑚海", "周杰伦、Lara梁心颐", 261_000L)
        val merged = MultiSourceMerge.merge(
            mapOf(
                MusicSources.NETEASE to listOf(a),
                MusicSources.KUWO to listOf(b),
            )
        )
        assertEquals(1, merged.size)
    }

    @Test
    fun `空结果与原顺序保留`() {
        assertTrue(MultiSourceMerge.merge(emptyMap()).isEmpty())
        val merged = MultiSourceMerge.merge(
            mapOf(
                MusicSources.NETEASE to listOf(
                    song(MusicSources.NETEASE, "1", "A", "X"),
                    song(MusicSources.NETEASE, "2", "B", "Y"),
                )
            )
        )
        assertEquals(listOf("A", "B"), merged.map { it.title })
    }
}
