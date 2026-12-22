package com.suisheng.player.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 匹配规则的边界测试。
 *
 * 断言里的数字就是**线上口径**：相似度刻度（10/7/3/0）、打分公式各项、自动采用四门槛。
 * 改阈值前先来这里看一眼，别只改常量。
 */
class SongMatchPolicyTest {

    // ---------------------------------------------------------------- 相似度刻度

    @Test
    fun `完全相同是 10`() {
        assertEquals(10, SongMatchPolicy.similarity("晴天", "晴天"))
    }

    @Test
    fun `一方包含另一方是 7`() {
        // 「晴天娃娃」包含「晴天」，归一化后是包含关系，不是「前 4 个字相同」那一档
        assertEquals(7, SongMatchPolicy.similarity("晴天", "晴天娃娃"))
        assertEquals(7, SongMatchPolicy.similarity("晴天娃娃", "晴天"))
    }

    @Test
    fun `前四个字相同但互不包含是 3`() {
        assertEquals(3, SongMatchPolicy.similarity("晴天娃娃机", "晴天娃娃鱼"))
    }

    @Test
    fun `完全不像和空串都是 0`() {
        assertEquals(0, SongMatchPolicy.similarity("晴天", "大雨"))
        assertEquals(0, SongMatchPolicy.similarity("", "晴天"))
        assertEquals(0, SongMatchPolicy.similarity("晴天", "   "))
    }

    @Test
    fun `括号里的版本后缀在归一化时被丢掉`() {
        // 这是「晴天」与「晴天 (Live)」相似度是 10 而不是 7 的原因：
        // 括号/方括号里的内容整段删掉，剩下的字完全一致。
        // 也就是说「Live / 伴奏」这类差别不靠相似度拦，而是靠变体标记单独判（见下面的用例）。
        assertEquals(10, SongMatchPolicy.similarity("晴天", "晴天 (Live)"))
        assertEquals(10, SongMatchPolicy.similarity("晴天", "晴天[伴奏]"))
    }

    // ---------------------------------------------------------------- 归一化

    @Test
    fun `归一化去掉大小写空白标点与括号内容`() {
        assertEquals("晴天", SongMatchPolicy.normalizeTitle("晴天 (Live)"))
        assertEquals("晴天", SongMatchPolicy.normalizeTitle(" 晴天 "))
        assertEquals("晴天", SongMatchPolicy.normalizeTitle("晴天[伴奏]"))
        assertEquals("helloworld", SongMatchPolicy.normalizeTitle("Hello World"))
        assertEquals("ab", SongMatchPolicy.normalizeTitle("A - B"))
        assertEquals("晴天", SongMatchPolicy.normalizeTitle("晴天："))
    }

    // ---------------------------------------------------------------- 歌手

    @Test
    fun `占位歌手名一律不算有用`() {
        assertFalse(SongMatchPolicy.isUsefulArtist(""))
        assertFalse(SongMatchPolicy.isUsefulArtist("   "))
        assertFalse(SongMatchPolicy.isUsefulArtist("未知歌手"))
        assertFalse(SongMatchPolicy.isUsefulArtist("本地音乐"))
        assertFalse(SongMatchPolicy.isUsefulArtist("<unknown>"))
        assertFalse(SongMatchPolicy.isUsefulArtist("Unknown"))
        assertTrue(SongMatchPolicy.isUsefulArtist("周杰伦"))
    }

    // ---------------------------------------------------------------- 变体标记

    @Test
    fun `变体标记只看候选多出来的那部分`() {
        assertTrue(SongMatchPolicy.hasUnexpectedVariantMarker("晴天 (Live)", "晴天"))
        // 用户自己的文件本来就是 Live 版：候选也带 live 不算多出来
        assertFalse(SongMatchPolicy.hasUnexpectedVariantMarker("晴天 (Live)", "晴天 (Live)"))
        assertTrue(SongMatchPolicy.hasUnexpectedVariantMarker("晴天 (KTV版伴奏)", "晴天 (Live)"))
        assertFalse(SongMatchPolicy.hasUnexpectedVariantMarker("晴天", "晴天"))
    }

    @Test
    fun `标题硬门槛是相似度 3`() {
        assertTrue(SongMatchPolicy.titleMatches("晴天", "晴天娃娃"))
        assertTrue(SongMatchPolicy.titleMatches("晴天娃娃机", "晴天娃娃鱼"))
        assertFalse(SongMatchPolicy.titleMatches("晴天", "大雨"))
    }

    // ---------------------------------------------------------------- 打分公式

    @Test
    fun `打分公式各项系数与时长分档`() {
        val query = MatchQuery(title = "晴天", artist = "周杰伦", durationMs = 269_000L)
        // 标题 10*10 + 歌手 10*6 + 时长一致（差 0s ≤3s）+8
        assertEquals(168, SongMatchPolicy.score(query, MatchMeta("晴天", "周杰伦", 269)))
        // 差 8s → ≤10s 档 +4
        assertEquals(164, SongMatchPolicy.score(query, MatchMeta("晴天", "周杰伦", 277)))
        // 差 20s → 中间档不加不减
        assertEquals(160, SongMatchPolicy.score(query, MatchMeta("晴天", "周杰伦", 289)))
        // 差 40s → >30s 档 -20
        assertEquals(140, SongMatchPolicy.score(query, MatchMeta("晴天", "周杰伦", 309)))
    }

    @Test
    fun `打分对多出来的变体词扣 25`() {
        val query = MatchQuery(title = "晴天", artist = "周杰伦", durationMs = 269_000L)
        // 168 - 25
        assertEquals(143, SongMatchPolicy.score(query, MatchMeta("晴天 (Live)", "周杰伦", 269)))
    }

    @Test
    fun `本地没有歌手时不打歌手分`() {
        val query = MatchQuery(title = "晴天", artist = "", durationMs = 269_000L)
        assertEquals(108, SongMatchPolicy.score(query, MatchMeta("晴天", "周杰伦", 269)))
    }

    @Test
    fun `任一侧没有时长时时长项不参与打分`() {
        val noLocalDuration = MatchQuery(title = "晴天", artist = "周杰伦", durationMs = 0L)
        assertEquals(160, SongMatchPolicy.score(noLocalDuration, MatchMeta("晴天", "周杰伦", 269)))

        val query = MatchQuery(title = "晴天", artist = "周杰伦", durationMs = 269_000L)
        assertEquals(160, SongMatchPolicy.score(query, MatchMeta("晴天", "周杰伦", 0)))
    }

    // ---------------------------------------------------------------- 自动采用门槛

    @Test
    fun `四项全满足才自动采用`() {
        val query = MatchQuery(title = "晴天", artist = "周杰伦", durationMs = 269_000L)
        assertTrue(SongMatchPolicy.meetsAutoAdopt(query, MatchMeta("晴天", "周杰伦", 269)))
        // 标题相似度 7（包含关系）也够
        assertTrue(SongMatchPolicy.meetsAutoAdopt(query, MatchMeta("晴天娃娃", "周杰伦", 269)))
    }

    @Test
    fun `标题只有 3 分时够入围但不够自动采用`() {
        val query = MatchQuery(title = "晴天娃娃机", artist = "周杰伦", durationMs = 269_000L)
        assertTrue(SongMatchPolicy.titleMatches(query.title, "晴天娃娃鱼"))
        assertFalse(SongMatchPolicy.meetsAutoAdopt(query, MatchMeta("晴天娃娃鱼", "周杰伦", 269)))
    }

    @Test
    fun `歌手对不上不自动采用`() {
        val query = MatchQuery(title = "晴天", artist = "周杰伦", durationMs = 269_000L)
        assertFalse(SongMatchPolicy.meetsAutoAdopt(query, MatchMeta("晴天", "某翻唱", 269)))
        // 本地歌手是占位名时不拿歌手项拦
        val placeholder = MatchQuery(title = "晴天", artist = "未知歌手", durationMs = 269_000L)
        assertTrue(SongMatchPolicy.meetsAutoAdopt(placeholder, MatchMeta("晴天", "某翻唱", 269)))
    }

    @Test
    fun `时长差 5 秒内自动采用 6 秒就要问`() {
        val query = MatchQuery(title = "晴天", artist = "周杰伦", durationMs = 269_000L)
        assertTrue(SongMatchPolicy.meetsAutoAdopt(query, MatchMeta("晴天", "周杰伦", 274)))
        assertFalse(SongMatchPolicy.meetsAutoAdopt(query, MatchMeta("晴天", "周杰伦", 275)))
    }

    @Test
    fun `候选没有时长时由单点开关决定是否阻断`() {
        val query = MatchQuery(title = "晴天", artist = "周杰伦", durationMs = 269_000L)
        assertEquals(
            !SongMatchPolicy.DURATION_UNKNOWN_BLOCKS_AUTO,
            SongMatchPolicy.meetsAutoAdopt(query, MatchMeta("晴天", "周杰伦", 0)),
        )
        // 本地也没有时长时，这一项根本不参与判断
        val noLocal = MatchQuery(title = "晴天", artist = "周杰伦", durationMs = 0L)
        assertTrue(SongMatchPolicy.meetsAutoAdopt(noLocal, MatchMeta("晴天", "周杰伦", 0)))
    }

    @Test
    fun `候选多出变体词不自动采用`() {
        val query = MatchQuery(title = "晴天", artist = "周杰伦", durationMs = 269_000L)
        // 归一化后标题一致、歌手一致、时长一致，但多了一个 live 标记 → 不自动换
        assertFalse(SongMatchPolicy.meetsAutoAdopt(query, MatchMeta("晴天 (Live)", "周杰伦", 269)))
        // 用户自己那首本来就是 Live 版时不再多扣
        val live = MatchQuery(title = "晴天 (Live)", artist = "周杰伦", durationMs = 269_000L)
        assertTrue(SongMatchPolicy.meetsAutoAdopt(live, MatchMeta("晴天 (Live)", "周杰伦", 269)))
    }

    // ---------------------------------------------------------------- 6.2 自动采用口径（默认用最优，绝不拿明显错的版本）

    @Test
    fun `自动流候选下标只留标题像且不带多余变体词的`() {
        val query = MatchQuery(title = "晴天", artist = "周杰伦", durationMs = 269_000L)
        val titles = listOf("晴天 (Live)", "晴天", "晴天娃娃", "大雨", "晴天[伴奏]")
        assertEquals(listOf(1, 2), SongMatchPolicy.autoAdoptableIndices(query, titles))
    }

    @Test
    fun `全部候选都带多余变体词时自动流没有可尝试项`() {
        val query = MatchQuery(title = "晴天", artist = "周杰伦", durationMs = 269_000L)
        assertEquals(
            emptyList<Int>(),
            SongMatchPolicy.autoAdoptableIndices(query, listOf("晴天 (Live)", "晴天 (伴奏)")),
        )
    }

    @Test
    fun `原曲本身带变体词时同版本还是首选`() {
        val query = MatchQuery(title = "晴天 (Live)", artist = "周杰伦", durationMs = 269_000L)
        assertTrue(SongMatchPolicy.isAutoPreferred(query, "晴天 (Live)"))
        assertFalse(SongMatchPolicy.isAutoPreferred(query, "晴天 (伴奏)"))
    }
}
