// ============================================================================
// PkceTest.kt —— PKCE 与 state 的正确性
// ============================================================================
// 覆盖契约第 15 节：RFC 7636 附录 B 向量、verifier 字符集与长度、
// constantTimeEquals。
//
// 这些用例的价值在于「把密码学边界钉死」：
//   - challenge 算错一个字符，线上表现是「所有用户都登不上」，而且服务端
//     只会回一句 "invalid_grant"，极难定位；
//   - constantTimeEquals 写错（比如误用 ==）不会报错，但安全属性直接消失。
// ============================================================================

package com.awilern.chat

import com.awilern.chat.auth.Pkce
import com.awilern.chat.data.security.Base64Codec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PkceTest {

    // ========================================================================
    // 1. RFC 7636 附录 B 官方测试向量
    // ========================================================================

    /**
     * 附录 B 给出的唯一一组官方向量。
     *
     * 这是本文件最重要的一条断言：只要 challenge() 的实现（含 SHA-256、
     * URL-safe 字母表、去填充三件事）有任何一处不对，这条必然挂。
     */
    @Test
    fun `RFC 7636 附录 B 的 challenge 向量`() {
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val expected = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"

        assertEquals(expected, Pkce.challenge(verifier))
    }

    @Test
    fun `challenge 是 43 字符且不含填充`() {
        // SHA-256 是 32 字节 → base64url 无填充恰好 43 字符
        val challenge = Pkce.challenge(Pkce.generateVerifier())
        assertEquals(43, challenge.length)
        assertFalse("不能出现 '=' 填充", challenge.contains('='))
    }

    @Test
    fun `challenge 只用 URL-safe 字母表`() {
        // 必须用 - 和 _，绝不能出现 + /（否则在 URL / 表单里会被转义，
        // 服务端算出的结果就对不上）
        repeat(20) {
            val challenge = Pkce.challenge(Pkce.generateVerifier())
            assertFalse("出现了 '+'", challenge.contains('+'))
            assertFalse("出现了 '/'", challenge.contains('/'))
            challenge.forEach { c ->
                assertTrue(
                    "非法字符 $c",
                    c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_',
                )
            }
        }
    }

    @Test
    fun `同一 verifier 多次计算结果稳定`() {
        val verifier = Pkce.generateVerifier()
        val first = Pkce.challenge(verifier)
        repeat(5) {
            assertEquals(first, Pkce.challenge(verifier))
        }
    }

    @Test
    fun `不同 verifier 得到不同 challenge`() {
        val a = Pkce.challenge(Pkce.generateVerifier())
        val b = Pkce.challenge(Pkce.generateVerifier())
        assertNotEquals(a, b)
    }

    // ========================================================================
    // 2. verifier 的长度与字符集
    // ========================================================================

    @Test
    fun `verifier 是 64 字符`() {
        assertEquals(64, Pkce.generateVerifier().length)
    }

    @Test
    fun `verifier 只含 RFC 7636 unreserved 字符`() {
        // 字符集必须是 A-Z a-z 0-9 - . _ ~
        // 含 + / = 会被 URL 转义；含空格更直接非法
        val allowed = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
        repeat(50) {
            Pkce.generateVerifier().forEach { c ->
                assertTrue("字符 '$c' 不在 unreserved 集合里", allowed.contains(c))
            }
        }
    }

    @Test
    fun `verifier 每次都不同`() {
        // 若 SecureRandom 被换成 Random 或种子被写死，这里会挂
        val samples = (1..50).map { Pkce.generateVerifier() }.toSet()
        assertEquals("50 次生成应当互不相同", 50, samples.size)
    }

    @Test
    fun `verifier 字符分布不退化`() {
        // 抽样检查：大量生成后应出现相当多的不同字符。
        // 若实现用 nextInt() % 66 引入模偏差、或字母表写错，这里会明显偏低。
        val text = (1..200).joinToString("") { Pkce.generateVerifier() }
        val distinct = text.toSet().size
        assertTrue("出现的不同字符过少：$distinct", distinct >= 40)
    }

    // ========================================================================
    // 3. state
    // ========================================================================

    @Test
    fun `state 是 32 字符且为字母数字`() {
        repeat(20) {
            val state = Pkce.randomState()
            assertEquals(32, state.length)
            state.forEach { c ->
                assertTrue(
                    "state 只应含字母数字，实际有 '$c'",
                    c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9',
                )
            }
        }
    }

    @Test
    fun `state 每次都不同`() {
        val samples = (1..50).map { Pkce.randomState() }.toSet()
        assertEquals(50, samples.size)
    }

    // ========================================================================
    // 4. constantTimeEquals
    // ========================================================================

    @Test
    fun `相同字符串返回 true`() {
        assertTrue(Pkce.constantTimeEquals("abc123", "abc123"))
        // state 的实际用法：拿暂存值跟自己比
        val state = Pkce.randomState()
        assertTrue(Pkce.constantTimeEquals(state, state))
        // 长度相同的两个不同随机 state 相比必须 false
        assertFalse(Pkce.constantTimeEquals(Pkce.randomState(), "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"))
    }

    @Test
    fun `不同字符串返回 false`() {
        assertFalse(Pkce.constantTimeEquals("abc123", "abc124"))
        // 只差最后一位也必须 false（这是 == 也能做到的部分，
        // 但常量的实现仍然要保证走完全程）
        assertFalse(Pkce.constantTimeEquals("aaaaaaaaaaaaaaaa", "aaaaaaaaaaaaaaab"))
        // 只差首位
        assertFalse(Pkce.constantTimeEquals("baaaaaaa", "aaaaaaa"))
    }

    @Test
    fun `前缀相同但长度不同返回 false`() {
        assertFalse(Pkce.constantTimeEquals("abcdef", "abcdefg"))
        assertFalse(Pkce.constantTimeEquals("abcdefg", "abcdef"))
        // 空串 vs 非空
        assertFalse(Pkce.constantTimeEquals("", "a"))
    }

    @Test
    fun `null 或空串一律返回 false`() {
        // 契约明确要求：任一为 null/空 → false。
        // 这条很关键：回调里缺 state 参数时绝不能因为「两边都 null」而放行。
        assertFalse(Pkce.constantTimeEquals(null, null))
        assertFalse(Pkce.constantTimeEquals(null, "abc"))
        assertFalse(Pkce.constantTimeEquals("abc", null))
        assertFalse(Pkce.constantTimeEquals("", ""))
        assertFalse(Pkce.constantTimeEquals("", "abc"))
        assertFalse(Pkce.constantTimeEquals("abc", ""))
    }

    @Test
    fun `大小写敏感`() {
        // state 是随机字母数字，大小写是熵的一部分，不能忽略
        assertFalse(Pkce.constantTimeEquals("ABC", "abc"))
    }

    @Test
    fun `中文与多字节内容也能正确比较`() {
        // 比较按 UTF-8 字节做，多字节字符不能被截断
        assertTrue(Pkce.constantTimeEquals("状态值", "状态值"))
        assertFalse(Pkce.constantTimeEquals("状态值", "状态量"))
    }

    // ========================================================================
    // 5. Base64Codec —— challenge 的底层依赖，单独钉一遍
    // ========================================================================
    // 为什么放在这里测：java.util.Base64 需要 API 26（本工程 minSdk 24），
    // 所以自己实现了 codec。手写的编码器最危险，必须用 RFC 4648 官方向量验证。

    @Test
    fun `Base64 标准编码符合 RFC 4648 向量`() {
        // RFC 4648 §10 的经典向量
        assertEquals("", Base64Codec.encodeStandard("".toByteArray()))
        assertEquals("Zg==", Base64Codec.encodeStandard("f".toByteArray()))
        assertEquals("Zm8=", Base64Codec.encodeStandard("fo".toByteArray()))
        assertEquals("Zm9v", Base64Codec.encodeStandard("foo".toByteArray()))
        assertEquals("Zm9vYg==", Base64Codec.encodeStandard("foob".toByteArray()))
        assertEquals("Zm9vYmE=", Base64Codec.encodeStandard("fooba".toByteArray()))
        assertEquals("Zm9vYmFy", Base64Codec.encodeStandard("foobar".toByteArray()))
    }

    @Test
    fun `Base64 URL-safe 无填充编码`() {
        // 0xFB 0xFF 0xBF 选得刻意：它的 6 位分组恰好全是 62/63，
        // 标准字母表会编出 "+/+/"，URL-safe 必须变成 "-_-_"。
        // 这条能同时验证「字母表切换」与「不补填充」两件事。
        val bytes = byteArrayOf(0xFB.toByte(), 0xFF.toByte(), 0xBF.toByte())

        assertEquals("+/+/", Base64Codec.encodeStandard(bytes))
        assertEquals("-_-_", Base64Codec.encodeUrlNoPad(bytes))

        val encoded = Base64Codec.encodeUrlNoPad(bytes)
        assertFalse(encoded.contains('+'))
        assertFalse(encoded.contains('/'))
        assertFalse(encoded.contains('='))
    }

    @Test
    fun `Base64 编解码往返`() {
        val cases = listOf(
            ByteArray(0),
            byteArrayOf(0),
            byteArrayOf(1, 2),
            byteArrayOf(1, 2, 3),
            "中文与 ASCII 混排 abc".toByteArray(Charsets.UTF_8),
            ByteArray(256) { (it and 0xFF).toByte() },
        )
        for (bytes in cases) {
            val encoded = Base64Codec.encodeStandard(bytes)
            assertTrue(
                "往返后不一致，长度 ${bytes.size}",
                Base64Codec.decode(encoded).contentEquals(bytes),
            )
        }
    }

    @Test
    fun `Base64 解码容忍 URL-safe 字母与缺失填充`() {
        val bytes = byteArrayOf(0xFB.toByte(), 0xFF.toByte(), 0xBF.toByte())
        val urlEncoded = Base64Codec.encodeUrlNoPad(bytes)
        // 没有 '=' 也要能解回来
        assertTrue(Base64Codec.decode(urlEncoded).contentEquals(bytes))
    }

    @Test
    fun `Base64 解码遇非法字符抛异常`() {
        // 静默容忍会让被篡改的密文解出乱码，掩盖真正的完整性错误
        var thrown = false
        try {
            Base64Codec.decode("ab*d")
        } catch (e: IllegalArgumentException) {
            thrown = true
        }
        assertTrue("非法字符应当抛 IllegalArgumentException", thrown)
    }
}
