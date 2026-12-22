package com.suisheng.player.data.auth

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 多平台登录客户端的纯解析逻辑（不联网）。 */
class PlatformAuthParsingTest {

    // ---------------------------------------------------------------- 通用

    @Test
    fun `Cookie 字段表拆解与拼回保持稳定`() {
        val map = parseCookieMap("token=abc; userid=42; token=def")
        assertEquals("def", map["token"])
        assertEquals("42", map["userid"])
        assertEquals("token=def; userid=42", joinCookieMap(map))
        assertTrue(parseCookieMap(null).isEmpty())
        assertTrue(parseCookieMap("没有等号").isEmpty())
    }

    @Test
    fun `Set-Cookie 解析不把删除指令当成新值`() {
        val headers = listOf(
            "Set-Cookie" to "p_skey=real; Path=/; Domain=graph.qq.com",
            "Set-Cookie" to "p_skey=; Path=/; Domain=qq.com; Max-Age=0",
            "Set-Cookie" to "qrsig=hello; Path=/",
            "Content-Type" to "text/html",
        )
        val cookies = cookiesFromHeaders(headers)
        assertEquals("real", cookies["p_skey"])
        assertEquals("hello", cookies["qrsig"])
        assertEquals(2, cookies.size)
    }

    // ---------------------------------------------------------------- 酷狗

    @Test
    fun `酷狗取码响应解析 qrcode`() {
        val body = """{"status":1,"error_code":0,"data":{"qrcode":"dd87fce9a3ecd4e86bdaec6530762a301001"}}"""
        assertEquals("dd87fce9a3ecd4e86bdaec6530762a301001", parseKugouQrKey(body))
        assertNull(parseKugouQrKey("""{"status":0,"error_code":20010,"data":{}}"""))
        assertNull(parseKugouQrKey("not json"))
    }

    @Test
    fun `酷狗扫码状态映射`() {
        assertEquals("waiting", mapKugouQrStatus(0))
        assertEquals("waiting", mapKugouQrStatus(1))
        assertEquals("scanned", mapKugouQrStatus(2))
        assertEquals("scanned", mapKugouQrStatus(3))
        assertEquals("success", mapKugouQrStatus(4))
        assertEquals("expired", mapKugouQrStatus(-1))
        assertEquals("expired", mapKugouQrStatus(5))
        assertEquals("expired", mapKugouQrStatus(6))
        assertEquals("failed", mapKugouQrStatus(99))
    }

    @Test
    fun `酷狗扫码轮询响应取 token 与数字 userid`() {
        val waiting = parseKugouQrState("""{"data":{"status":1},"status":1,"error_code":0}""")
        assertNotNull(waiting)
        assertEquals(1, waiting!!.status)
        assertEquals("", waiting.token)
        assertEquals("", waiting.userId)

        val ok = parseKugouQrState("""{"data":{"status":4,"token":"tok","userid":123456},"status":1}""")
        assertNotNull(ok)
        assertEquals(4, ok!!.status)
        assertEquals("tok", ok.token)
        assertEquals("123456", ok.userId)

        val textId = parseKugouQrState("""{"data":{"status":4,"token":"tok","userid":"9988"}}""")
        assertEquals("9988", textId?.userId)
        assertNull(parseKugouQrState("{}"))
    }

    // ---------------------------------------------------------------- QQ 音乐

    @Test
    fun `微信扫码页取 uuid`() {
        val html = """<script>window.QRLogin.uuid = "0912y5KK0N7JGa12";</script>"""
        assertEquals("0912y5KK0N7JGa12", parseWxQrUuid(html))
        assertEquals("abc_-123", parseWxQrUuid("""<img src="/connect/qrcode/abc_-123">"""))
        assertEquals("u1", parseWxQrUuid("https://open.weixin.qq.com/connect/l/qrconnect?uuid=u1&x=1"))
        assertNull(parseWxQrUuid("<html>被风控的页面</html>"))
    }

    @Test
    fun `微信扫码轮询响应解析`() {
        val waiting = parseWxQrPoll("window.wx_errcode=408;window.wx_code='';")
        assertEquals("408", waiting.code)
        assertEquals("", waiting.wxCode)

        val ok = parseWxQrPoll("""window.wx_errcode=405;window.wx_code="CODE123";""")
        assertEquals("405", ok.code)
        assertEquals("CODE123", ok.wxCode)
    }

    @Test
    fun `QQ 号规范化与音乐 key 别名补齐`() {
        assertEquals("123456", normalizeQqUin(mapOf("uin" to "o00123456")))
        assertEquals("123456", normalizeQqUin(mapOf("wxuin" to "123456")))
        assertEquals("euin_abc", normalizeQqUin(mapOf("euin" to "euin_abc")))
        assertEquals("", normalizeQqUin(emptyMap()))

        val cookies = mutableMapOf("musicid" to "123456", "musickey" to "W_Xkey", "p_skey" to "x")
        normalizeQqCookie(cookies)
        assertEquals("123456", cookies["uin"])
        assertEquals("W_Xkey", cookies["qm_keyst"])
        assertEquals("W_Xkey", cookies["qqmusic_key"])
        assertEquals("W_Xkey", qqMusicKey(cookies))
    }

    @Test
    fun `微信 code 换来的登录态可拼成可用 Cookie`() {
        val body = """{"code":0,"req":{"code":0,"data":{"musicid":123456,"musickey":"W_X77","refresh_key":"rk","openid":"oid"}}}"""
        val cookie = parseQqWxLoginResponse(body, mapOf("p_skey" to "ps"))
        assertNotNull(cookie)
        assertTrue(cookie!!.contains("qm_keyst=W_X77"))
        assertTrue(cookie.contains("qqmusic_key=W_X77"))
        assertTrue(cookie.contains("uin=123456"))
        assertNull(parseQqWxLoginResponse("""{"code":0,"req":{"code":-1000,"msg":"fail"}}""", emptyMap()))
        assertNull(parseQqWxLoginResponse("""{"code":0,"req":{"code":0,"data":{}}}""", emptyMap()))
    }

    @Test
    fun `QQ 账号资料响应解析`() {
        val body = """{"code":0,"request":{"code":0,"data":{"info":{"nick":"小明","logo":"http://q.qlogo.cn/x.png"}}}}"""
        val profile = parseQqProfile(body, "123456")
        assertNotNull(profile)
        assertEquals("123456", profile!!.userId)
        assertEquals("小明", profile.nickname)
        assertEquals("https://q.qlogo.cn/x.png", profile.avatarUrl)
        assertNull(parseQqProfile("""{"code":0,"request":{"code":1000}}""", "123456"))
        assertNull(parseQqProfile("""{"code":0,"request":{"code":0,"data":{"info":{"nick":""}}}}""", "123456"))
    }

    // ---------------------------------------------------------------- 酷我

    @Test
    fun `酷我公开资料接口解析`() {
        val ok = """{"code":200,"data":{"userInfo":{"nickname":"小酷","headImg":"//img1.kuwo.cn/a.jpg"},"payInfo":{"isVip":1}}}"""
        val profile = parseKuwoProfile(ok, "10001")
        assertNotNull(profile)
        assertEquals("10001", profile!!.userId)
        assertEquals("小酷", profile.nickname)
        assertEquals("https://img1.kuwo.cn/a.jpg", profile.avatarUrl)

        assertNull(parseKuwoProfile("""{"code":11031,"msg":"用户已注销账户"}""", "10001"))
        assertNull(parseKuwoProfile("""{"code":200,"data":{"userInfo":{"nickname":""}}}""", "10001"))
        assertNull(parseKuwoProfile("<html>402</html>", "10001"))
    }

    // ---------------------------------------------------------------- 咪咕

    @Test
    fun `咪咕 Cookie 字段解码与资料解析`() {
        assertEquals("咪咕用户", decodeMiguField("%E5%92%AA%E5%92%95%E7%94%A8%E6%88%B7"))
        assertEquals("https://x/a.png", normalizeMiguAvatar("//x/a.png"))

        val body = """{"success":"true","data":{"user":{"nickname":"咪咕用户","avatar":{"midAvatar":"//x/a.png"}}}}"""
        val info = parseMiguUserInfo(body)
        assertNotNull(info)
        assertEquals("咪咕用户", info!!.first)
        assertEquals("https://x/a.png", info.second)
        assertNull(parseMiguUserInfo("""{"success":"false"}"""))
        assertNull(parseMiguUserInfo("""{"success":"true","data":{"user":{"nickname":""}}}"""))
        assertNull(parseMiguUserInfo("<!doctype html><html></html>"))
    }

    @Test
    fun `Cookie 文本处理后仍可作为 JSON 键值读取`() {
        val map = parseCookieMap("migu_music_nickname=%E5%92%AA%E5%92%95; migu_music_platinum=1")
        assertEquals("%E5%92%AA%E5%92%95", map["migu_music_nickname"])
        assertTrue(JSONObject(map).has("migu_music_platinum"))
    }
}
