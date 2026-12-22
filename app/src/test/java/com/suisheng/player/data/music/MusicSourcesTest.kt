package com.suisheng.player.data.music

import com.suisheng.player.util.MediaPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 音源注册表 + 酷我单引号响应解析（纯逻辑，不联网）。 */
class MusicSourcesTest {

    @Test
    fun `注册表覆盖全部已知音源且顺序稳定`() {
        assertEquals(
            listOf(
                MusicSources.NETEASE,
                MusicSources.KUWO,
                MusicSources.TENCENT,
                MusicSources.KUGOU,
                MusicSources.MIGU,
            ),
            MusicSources.all().map { it.id },
        )
        for (id in MusicSources.defaultOrder) {
            assertTrue(MusicSources.isKnown(id))
            assertEquals(id, MusicSources.spec(id)?.id)
        }
        assertFalse(MusicSources.isKnown("unknown_source"))
        assertNull(MusicSources.spec("unknown_source"))
    }

    @Test
    fun `五个平台都具备可用的登录方式`() {
        val login = MusicSources.all().filter { it.supportsLogin }.map { it.id }
        assertEquals(
            listOf(
                MusicSources.NETEASE,
                MusicSources.KUWO,
                MusicSources.TENCENT,
                MusicSources.KUGOU,
                MusicSources.MIGU,
            ),
            login,
        )
    }

    @Test
    fun `扫码能力按平台如实声明`() {
        val clients = MusicSources.all().associate { it.id to com.suisheng.player.data.auth.PlatformAuthClients.clientFor(it.id) }
        assertNotNull(clients[MusicSources.NETEASE])
        assertNotNull(clients[MusicSources.KUGOU])
        assertNotNull(clients[MusicSources.TENCENT])
        assertNotNull(clients[MusicSources.KUWO])
        assertNotNull(clients[MusicSources.MIGU])
        assertTrue(clients[MusicSources.NETEASE]!!.supportsQr)
        assertTrue(clients[MusicSources.KUGOU]!!.supportsQr)
        assertTrue(clients[MusicSources.TENCENT]!!.supportsQr)
        assertFalse(clients[MusicSources.KUWO]!!.supportsQr)
        assertFalse(clients[MusicSources.MIGU]!!.supportsQr)
    }

    @Test
    fun `直连源不依赖第三方接口基址`() {
        assertEquals(true, MusicSources.spec(MusicSources.NETEASE)?.direct)
        assertEquals(true, MusicSources.spec(MusicSources.KUWO)?.direct)
        assertEquals(false, MusicSources.spec(MusicSources.TENCENT)?.direct)
        assertEquals(false, MusicSources.spec(MusicSources.KUGOU)?.direct)
        assertEquals(false, MusicSources.spec(MusicSources.MIGU)?.direct)
    }

    @Test
    fun `未知平台名回落到在线音乐`() {
        assertEquals(com.suisheng.player.R.string.music_source_unknown, MusicSources.labelRes("unknown_source"))
        assertTrue(MusicSources.labelRes(MusicSources.NETEASE) != 0)
    }

    // ---------------------------------------------------------------- 酷我解析

    @Test
    fun `酷我单引号响应可解析出歌曲`() {
        val body = "{\n" +
            "'TOTAL':'2',\n" +
            "'abslist':[\n" +
            "{'SONGNAME':'晴天','ARTIST':'周杰伦','ALBUM':'叶惠美','DURATION':'269','MUSICRID':'MUSIC_51685512'},\n" +
            "{'SONGNAME':'夜曲','ARTIST':'周杰伦','ALBUM':'十一月的萧邦','DURATION':'226','MUSICRID':'MUSIC_51685513'}\n" +
            "]\n}"
        val songs = KuwoSource.parseSearchResponse(body)
        assertNotNull(songs)
        assertEquals(2, songs!!.size)
        val first = songs[0]
        assertEquals("晴天", first.title)
        assertEquals("周杰伦", first.artist)
        // 专辑名写入 path 的 album 参数（Song.album 是在线库回填用的可选字段）
        val parts = MediaPath.parseOnline(first.path)
        assertEquals("叶惠美", parts?.album)
        assertEquals(269_000L, first.durationMs)
        assertEquals(MusicSources.KUWO, parts?.source)
        assertEquals("51685512", parts?.trackId)
    }

    @Test
    fun `带变体标记的条目挪到末尾但不会丢`() {
        val body = "{'abslist':[" +
            "{'SONGNAME':'晴天 (DJ版)','ARTIST':'DJ小明','ALBUM':'','DURATION':'240','MUSICRID':'MUSIC_1'}," +
            "{'SONGNAME':'晴天','ARTIST':'周杰伦','ALBUM':'叶惠美','DURATION':'269','MUSICRID':'MUSIC_2'}," +
            "{'SONGNAME':'晴天 (伴奏)','ARTIST':'某某','ALBUM':'','DURATION':'269','MUSICRID':'MUSIC_3'}" +
            "]}"
        val songs = KuwoSource.parseSearchResponse(body)
        assertNotNull(songs)
        assertEquals(3, songs!!.size)
        assertEquals("晴天", songs[0].title)
        assertEquals("晴天 (DJ版)", songs[1].title)
        assertEquals("晴天 (伴奏)", songs[2].title)
    }

    @Test
    fun `响应里没有 abslist 视为失败而不是零条`() {
        assertNull(KuwoSource.parseSearchResponse("<html>被劫持的页面</html>"))
        assertNull(KuwoSource.parseSearchResponse("{\"error\":\"bad request\"}"))
    }

    @Test
    fun `abslist 为空数组是零条结果`() {
        val songs = KuwoSource.parseSearchResponse("{'abslist':[]}")
        assertNotNull(songs)
        assertTrue(songs!!.isEmpty())
    }

    @Test
    fun `缺失或非法的条目被跳过`() {
        val body = "{'abslist':[" +
            "{'SONGNAME':'','ARTIST':'X','MUSICRID':'MUSIC_1'}," +
            "{'SONGNAME':'没有ID','ARTIST':'X'}," +
            "{'SONGNAME':'正常','MUSICRID':'MUSIC_3'}" +
            "]}"
        val songs = KuwoSource.parseSearchResponse(body)
        assertEquals(listOf("正常"), songs?.map { it.title })
        assertEquals(0L, songs?.get(0)?.durationMs)
        assertEquals("未知歌手", songs?.get(0)?.artist)
    }
}
