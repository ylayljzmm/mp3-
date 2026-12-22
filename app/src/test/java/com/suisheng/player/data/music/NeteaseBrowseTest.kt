package com.suisheng.player.data.music

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 网易云浏览接口的纯解析测试（6.2）：样例 JSON 按实测接口字段裁剪。
 * 不联网，只约束「字段映射 / 去重分组 / 封面规整 / 无效项跳过」这些线上口径。
 */
class NeteaseBrowseTest {

    @Test
    fun `榜单解析保留字段并跳过无效项`() {
        val json = JSONObject(
            """{"code":200,"list":[
              {"id":19723756,"name":"飙升榜","coverImgUrl":"http://p1.music.126.net/abc.jpg?imageView=1&x=1","updateFrequency":"每天更新","description":"每天更新","trackCount":100,"playCount":12345678},
              {"id":0,"name":"无效"},
              {"id":3778678,"name":"热歌榜"}
            ]}"""
        )
        val charts = NeteaseBrowse.parseCharts(json)!!
        assertEquals(2, charts.size)
        val first = charts[0]
        assertEquals("19723756", first.id)
        assertEquals("飙升榜", first.name)
        assertEquals("https://p1.music.126.net/abc.jpg?param=240y240", first.coverUrl)
        assertEquals("每天更新", first.updateFrequency)
        assertEquals(100, first.trackCount)
        assertEquals(12345678L, first.playCount)
        val second = charts[1]
        assertEquals("3778678", second.id)
        assertNull(second.coverUrl)
        assertEquals(0, second.trackCount)
        assertEquals(0L, second.playCount)
        assertNull(NeteaseBrowse.parseCharts(JSONObject("{}")))
    }

    @Test
    fun `分类解析全部在前 热门随后 其余最多补八个`() {
        val others = (0..9).joinToString(",") { """{"name":"其他$it","resourceCount":${it + 1}}""" }
        val json = JSONObject(
            """{"code":200,"all":{"name":"全部歌单","resourceCount":1000},
               "sub":[{"name":"全部","resourceCount":1000,"hot":true},
                      {"name":"流行","resourceCount":50,"hot":true},
                      {"name":"摇滚","resourceCount":30},
                      $others]}"""
        )
        val categories = NeteaseBrowse.parseCategories(json)!!
        assertEquals(1 + 1 + 8, categories.size)
        assertEquals("全部", categories[0].name)
        assertEquals(1000, categories[0].count)
        assertEquals("流行", categories[1].name)
        // 非热门分类按目录原顺序补足上限：先「摇滚」，再「其他0..6」（超过 8 个的截掉）
        assertEquals("摇滚", categories[2].name)
        assertEquals("其他0", categories[3].name)
        assertEquals("其他6", categories[9].name)
        // 「全部」只留一个（来自 all，不重复收 sub 里的同名项）
        assertEquals(1, categories.count { it.name == "全部" })
        assertNull(NeteaseBrowse.parseCategories(JSONObject("{}")))
    }

    @Test
    fun `歌单解析统一浮点播放量 规整封面 回退收藏数`() {
        val array = JSONArray(
            """[
              {"id":123,"name":"歌单一","picUrl":"https://p2.music.126.net/a.jpg?imageView=1","trackCount":40,"playCount":2.52E7,"subscribedCount":0,"bookCount":321,"creator":{"nickname":"小明"}},
              {"id":456,"name":"歌单二","coverImgUrl":"https://p2.music.126.net/b.jpg","playCount":"12345","subscribedCount":88}
            ]"""
        )
        val list = NeteaseBrowse.parsePlaylists(array)!!
        assertEquals(2, list.size)
        val first = list[0]
        assertEquals("123", first.id)
        assertEquals("歌单一", first.name)
        assertEquals("https://p2.music.126.net/a.jpg?param=240y240", first.coverUrl)
        assertEquals(40, first.trackCount)
        assertEquals(25200000L, first.playCount)
        assertEquals(321L, first.subscribedCount)
        assertEquals("小明", first.creator)
        val second = list[1]
        assertEquals(12345L, second.playCount)
        assertEquals(88L, second.subscribedCount)
        assertNull(second.creator)
        assertNull(NeteaseBrowse.parsePlaylists(null))
    }

    @Test
    fun `用户歌单按创建者是否本人分组`() {
        val json = JSONObject(
            """{"playlist":[
              {"id":1,"name":"我建的","coverImgUrl":"https://example.com/a.jpg","trackCount":2,"creator":{"userId":42,"nickname":"我"}},
              {"id":2,"name":"我收藏的","trackCount":5,"creator":{"userId":7,"nickname":"别人"}}
            ]}"""
        )
        val groups = NeteaseBrowse.parseUserPlaylists("42", json)!!
        assertEquals(listOf("我建的"), groups.created.map { it.name })
        assertEquals("https://example.com/a.jpg", groups.created[0].coverUrl)
        assertEquals(listOf("我收藏的"), groups.subscribed.map { it.name })
        assertNull(NeteaseBrowse.parseUserPlaylists("42", JSONObject("{}")))
    }

    @Test
    fun `封面地址统一 https 且只给网易云图床加缩略图参数`() {
        assertNull(NeteaseBrowse.coverUrl(null))
        assertNull(NeteaseBrowse.coverUrl("ftp://example.com/a.jpg"))
        assertEquals(
            "https://p1.music.126.net/a.jpg?param=240y240",
            NeteaseBrowse.coverUrl("http://p1.music.126.net/a.jpg?imageView=1"),
        )
        assertEquals("https://example.com/a.jpg", NeteaseBrowse.coverUrl("http://example.com/a.jpg"))
    }
}
