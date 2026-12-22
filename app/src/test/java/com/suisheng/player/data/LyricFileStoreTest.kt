package com.suisheng.player.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 私有兜底歌词的纯文件逻辑（不依赖 Android Context）：键稳定性与原子写。 */
class LyricFileStoreTest {

    @Test
    fun `私有兜底键只由曲目路径决定且稳定`() {
        val a1 = LyricFileStore.privateLyricKey("/storage/emulated/0/Music/晴天.mp3")
        val a2 = LyricFileStore.privateLyricKey("/storage/emulated/0/Music/晴天.mp3")
        val b = LyricFileStore.privateLyricKey("/storage/emulated/0/Music/稻香.mp3")
        assertEquals(a1, a2)
        assertFalse(a1 == b)
        assertEquals(32, a1.length)
        assertTrue(a1.all { it in "0123456789abcdef" })
    }

    @Test
    fun `私有兜底目录在 filesDir 下的 song_lyrics`() {
        val root = File("/tmp/example-files")
        assertEquals("song_lyrics", LyricFileStore.PRIVATE_DIR)
        assertEquals(File(root, "song_lyrics"), LyricFileStore.privateLyricDir(root))
    }

    @Test
    fun `原子写会建目录_覆盖旧内容_不留临时文件`() {
        val dir = Files.createTempDirectory("lyric-store-test").toFile()
        try {
            val target = File(dir, "nested/song.lrcx")
            assertTrue(LyricFileStore.writeFileAtomically(target, "first"))
            assertEquals("first", target.readText())
            assertTrue(LyricFileStore.writeFileAtomically(target, "second"))
            assertEquals("second", target.readText())
            val leftovers = target.parentFile?.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
            assertTrue("不应残留临时文件：$leftovers", leftovers.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}
