package com.suisheng.player.data.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cookie 清洗规则。 */
class CookieSanitizerTest {

    @Test
    fun `去掉 Cookie 前缀与换行`() {
        val raw = "Cookie: MUSIC_U=abc123; __csrf=xyz\n"
        assertEquals("MUSIC_U=abc123; __csrf=xyz", CookieSanitizer.sanitize(raw))
    }

    @Test
    fun `丢掉 Set-Cookie 的属性项`() {
        val raw = "MUSIC_U=abc; Path=/; Domain=.music.163.com; Max-Age=1296000; Expires=Wed, 21 Oct 2030 07:28:00 GMT; HttpOnly; Secure; SameSite=None"
        assertEquals("MUSIC_U=abc", CookieSanitizer.sanitize(raw))
    }

    @Test
    fun `同名后者覆盖前者`() {
        assertEquals(
            "MUSIC_U=new; __csrf=keep",
            CookieSanitizer.sanitize("MUSIC_U=old; __csrf=keep; MUSIC_U=new"),
        )
    }

    @Test
    fun `值里的等号保留`() {
        assertEquals("token=ab==cd==", CookieSanitizer.sanitize("token=ab==cd=="))
    }

    @Test
    fun `空白或无效输入返回 null`() {
        assertNull(CookieSanitizer.sanitize(null))
        assertNull(CookieSanitizer.sanitize("   "))
        assertNull(CookieSanitizer.sanitize("Path=/; HttpOnly"))
        assertNull(CookieSanitizer.sanitize("没有等号的一串字"))
    }

    @Test
    fun `超长输入拒绝`() {
        val big = "a=" + "x".repeat(9_000)
        assertNull(CookieSanitizer.sanitize(big))
    }

    @Test
    fun `hasValue 只看非空值`() {
        val cookie = "MUSIC_U=abc; __csrf="
        assertTrue(CookieSanitizer.hasValue(cookie, "MUSIC_U"))
        assertFalse(CookieSanitizer.hasValue(cookie, "__csrf"))
        assertFalse(CookieSanitizer.hasValue(cookie, "NMTID"))
        assertFalse(CookieSanitizer.hasValue(null, "MUSIC_U"))
        // 前缀相同但名字不同的不算
        assertFalse(CookieSanitizer.hasValue("X_MUSIC_U=abc", "MUSIC_U"))
    }
}
