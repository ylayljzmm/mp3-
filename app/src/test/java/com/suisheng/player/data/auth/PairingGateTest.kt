package com.suisheng.player.data.auth

import java.security.SecureRandom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 局域网手机填写的配对码规则：6 位、一次性、5 分钟过期。 */
class PairingGateTest {

    @Test
    fun `正确配对码只能成功一次`() {
        val gate = PairingGate("123456", createdAtMs = 1_000L)
        assertTrue(gate.tryAccept("123456", nowMs = 2_000L))
        assertFalse("用过的码立即作废", gate.tryAccept("123456", nowMs = 2_500L))
    }

    @Test
    fun `错误配对码不消耗配额`() {
        val gate = PairingGate("123456", createdAtMs = 1_000L)
        assertFalse(gate.tryAccept("654321", nowMs = 2_000L))
        assertTrue(gate.tryAccept("123456", nowMs = 2_000L))
    }

    @Test
    fun `输入前后空格会先 trim`() {
        val gate = PairingGate("123456", createdAtMs = 1_000L)
        assertTrue(gate.tryAccept(" 123456 ", nowMs = 1_500L))
    }

    @Test
    fun `5 分钟后过期`() {
        val gate = PairingGate("123456", createdAtMs = 1_000L)
        assertEquals(1_000L + 5 * 60_000L, gate.expiresAtMs())
        assertFalse(gate.isExpired(1_000L + 5 * 60_000L))
        assertTrue(gate.isExpired(1_000L + 5 * 60_000L + 1L))
        assertFalse(gate.tryAccept("123456", nowMs = 1_000L + 5 * 60_000L + 1L))
    }

    @Test
    fun `默认有效期是 5 分钟`() {
        assertEquals(5 * 60_000L, PairingGate.DEFAULT_TTL_MS)
    }

    @Test
    fun `生成的配对码总是 6 位数字`() {
        val random = SecureRandom()
        repeat(50) {
            val code = PairingGate.generateCode(random)
            assertEquals(6, code.length)
            assertTrue("应为纯数字：$code", code.all { it.isDigit() })
            // 可以正常通过校验
            val gate = PairingGate(code, createdAtMs = 0L)
            assertTrue(gate.tryAccept(code, nowMs = 0L))
        }
    }
}
