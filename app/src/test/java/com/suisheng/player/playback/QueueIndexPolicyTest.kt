package com.suisheng.player.playback

import com.suisheng.player.model.Song
import org.junit.Assert.assertEquals
import org.junit.Test

class QueueIndexPolicyTest {

    private fun song(path: String) = Song(id = path.hashCode().toLong(), title = path, artist = "", path = path, lrcPath = null)

    @Test
    fun `按路径找到时返回真实索引`() {
        val songs = listOf(song("/a.mp3"), song("/b.mp3"), song("/c.mp3"))
        assertEquals(2, QueueIndexPolicy.indexForPath(songs, "/c.mp3"))
        assertEquals(0, QueueIndexPolicy.indexForPath(songs, "/a.mp3"))
    }

    @Test
    fun `找不到或没有记录时退回默认索引而不是强找`() {
        val songs = listOf(song("/a.mp3"), song("/b.mp3"))
        assertEquals(0, QueueIndexPolicy.indexForPath(songs, "/missing.mp3"))
        assertEquals(0, QueueIndexPolicy.indexForPath(songs, null))
        assertEquals(1, QueueIndexPolicy.indexForPath(songs, "/missing.mp3", fallback = 1))
    }

    @Test
    fun `越界的 fallback 被钳进列表范围_空队列返回 0`() {
        val songs = listOf(song("/a.mp3"), song("/b.mp3"))
        assertEquals(1, QueueIndexPolicy.indexForPath(songs, null, fallback = 99))
        assertEquals(0, QueueIndexPolicy.indexForPath(songs, null, fallback = -5))
        assertEquals(0, QueueIndexPolicy.indexForPath(emptyList(), "/a.mp3"))
    }
}
