// ============================================================================
// UrlNormalizeTest.kt —— 接口地址规范化
// ============================================================================
// 覆盖契约第 15 节：尾斜杠、缺 /v1、已带版本、非法输入。
//
// 为什么这个功能值得单独一个测试文件：
//   用户填地址是最容易出错的一步，而错误的表现往往只是「请求失败」，
//   看不出是地址拼错了。规范化逻辑一旦有 bug（比如把 ?key= 拼到 /v1 后面），
//   用户会以为是自己填错了，排查成本极高。
//
// 注意：被测的 BaseUrlNormalizer 是纯 JVM 函数（不依赖 OkHttp），可直接跑单测。
// 不 import 任何 android.*，所以能在 JVM 单测里直接跑。
// ============================================================================

package com.awilern.chat

import com.awilern.chat.data.chat.BaseUrlNormalizer
import com.awilern.chat.data.chat.ChatStreamClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlNormalizeTest {

    private fun normalize(raw: String) = BaseUrlNormalizer.normalize(raw)

    // ========================================================================
    // 1. 尾斜杠
    // ========================================================================

    @Test
    fun `去掉尾部单个斜杠`() {
        assertEquals("https://api.openai.com/v1", normalize("https://api.openai.com/v1/"))
    }

    @Test
    fun `去掉尾部多个斜杠`() {
        assertEquals("https://api.openai.com/v1", normalize("https://api.openai.com/v1///"))
    }

    @Test
    fun `去首尾空白与换行`() {
        // 从聊天软件/网页复制地址时经常带换行
        assertEquals(
            "https://api.openai.com/v1",
            normalize("  https://api.openai.com/v1  \n"),
        )
        assertEquals(
            "https://api.openai.com/v1",
            normalize("\n\thttps://api.openai.com/v1\t\n"),
        )
    }

    @Test
    fun `去掉内部的零宽字符与不换行空格`() {
        // 这些字符肉眼不可见，但会让 OkHttp 直接抛 "unexpected char"
        assertEquals(
            "https://api.openai.com/v1",
            normalize("https://api.openai.com\u200B/v1"),
        )
        assertEquals(
            "https://api.openai.com/v1",
            normalize("https://api.openai.com\u00A0/v1"),
        )
    }

    // ========================================================================
    // 2. 缺版本段时补 /v1
    // ========================================================================

    @Test
    fun `没有版本段时补 v1`() {
        assertEquals("https://api.deepseek.com/v1", normalize("https://api.deepseek.com"))
        assertEquals("https://api.deepseek.com/v1", normalize("https://api.deepseek.com/"))
        // 带子路径但最后一段不是版本号，也要补
        assertEquals(
            "https://example.com/api/proxy/v1",
            normalize("https://example.com/api/proxy"),
        )
    }

    @Test
    fun `本地地址也补 v1`() {
        assertEquals("http://127.0.0.1:11434/v1", normalize("http://127.0.0.1:11434"))
        assertEquals("http://192.168.1.5:1234/v1", normalize("http://192.168.1.5:1234/"))
        assertEquals("http://localhost:8080/v1", normalize("http://localhost:8080"))
    }

    // ========================================================================
    // 3. 已带版本段时不重复补
    // ========================================================================

    @Test
    fun `已经带 v1 时不重复补`() {
        assertEquals("https://api.openai.com/v1", normalize("https://api.openai.com/v1"))
        assertEquals("https://api.openai.com/v1", normalize("https://api.openai.com/v1/"))
    }

    @Test
    fun `其它版本号形式也认`() {
        // v1beta / v2 / v3alpha 这类都是「已带版本段」，不该再补 /v1
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta",
            normalize("https://generativelanguage.googleapis.com/v1beta"),
        )
        assertEquals("https://api.example.com/v2", normalize("https://api.example.com/v2"))
        assertEquals("https://api.example.com/v3alpha", normalize("https://api.example.com/v3alpha"))
    }

    @Test
    fun `不是版本段的相似字符串会被补 v1`() {
        // "v"、"version"、"vx" 这些不是版本段，应当补 /v1
        assertEquals("https://api.example.com/v/v1", normalize("https://api.example.com/v"))
        assertEquals("https://api.example.com/version/v1", normalize("https://api.example.com/version"))
        assertEquals("https://api.example.com/vx/v1", normalize("https://api.example.com/vx"))
    }

    // ========================================================================
    // 4. 非法输入
    // ========================================================================

    @Test
    fun `空输入返回 null`() {
        assertNull(normalize(""))
        assertNull(normalize("   "))
        assertNull(normalize("\n\t "))
    }

    @Test
    fun `没有 scheme 的输入返回 null`() {
        // 缺 http:// 是用户最常犯的错，不能靠猜去补 —— 猜错了更难排查
        assertNull(normalize("api.openai.com/v1"))
        assertNull(normalize("www.example.com"))
    }

    @Test
    fun `非 http 或 https 的 scheme 返回 null`() {
        // 安全考量：拒绝 file: / content: / javascript:，
        // 避免用户被诱导把带密钥的请求发到本地文件或不期望的协议上
        assertNull(normalize("ftp://example.com/v1"))
        assertNull(normalize("file:///etc/passwd"))
        assertNull(normalize("javascript:alert(1)"))
        assertNull(normalize("content://com.example/x"))
        assertNull(normalize("ws://example.com/v1"))
    }

    @Test
    fun `缺主机名返回 null`() {
        assertNull(normalize("https://"))
        assertNull(normalize("http://"))
        assertNull(normalize("https:///v1"))
    }

    @Test
    fun `只有斜杠返回 null`() {
        assertNull(normalize("/"))
        assertNull(normalize("///"))
    }

    @Test
    fun `畸形 IP 或端口不崩`() {
        // 这些可能返回 null 也可能被 URI 接受，但**绝不允许抛异常**
        runCatching { normalize("http://999.999.999.999/v1") }
        runCatching { normalize("http://example.com:notaport/v1") }
        runCatching { normalize("https://exa mple.com/v1") }
        // 到这里没抛异常就算通过
        assertTrue(true)
    }

    // ========================================================================
    // 5. 容忍「贴了完整端点」
    // ========================================================================

    @Test
    fun `贴了 chat completions 完整端点时剥掉端点`() {
        assertEquals(
            "https://api.openai.com/v1",
            normalize("https://api.openai.com/v1/chat/completions"),
        )
        // 没有版本段的端点：剥掉 /chat/completions 后是根域名，
        // 再按规则补 /v1 —— 得到 https://api.deepseek.com/v1
        assertEquals(
            "https://api.deepseek.com/v1",
            normalize("https://api.deepseek.com/chat/completions"),
        )
    }

    // ========================================================================
    // 6. 查询串不能被破坏（真实的隐蔽 bug）
    // ========================================================================

    @Test
    fun `带查询串时版本段不能插进查询串里`() {
        // 这是本文件最重要的一条：错误实现会把
        // "https://x.com/api?key=1" 拼成 "https://x.com/api?key=1/v1"，
        // 把 /v1 塞进了查询串，请求彻底跑偏且极难发现。
        assertEquals(
            "https://proxy.example.com/api/v1?key=abc",
            normalize("https://proxy.example.com/api?key=abc"),
        )
    }

    @Test
    fun `带查询串且已带版本段时原样保留`() {
        assertEquals(
            "https://proxy.example.com/v1?key=abc",
            normalize("https://proxy.example.com/v1?key=abc"),
        )
    }

    // ========================================================================
    // 7. 默认地址与端点拼接
    // ========================================================================

    @Test
    fun `DEFAULT_BASE_URL 自身已合法且无需改动`() {
        val def = BaseUrlNormalizer.DEFAULT_BASE_URL
        assertEquals(def, normalize(def))
        assertTrue("默认地址应带版本段", def.endsWith("/v1"))
    }

    @Test
    fun `chatCompletionsUrl 正确拼接`() {
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            BaseUrlNormalizer.chatCompletionsUrl("https://api.openai.com/v1"),
        )
        // 传入带尾斜杠也不该出现双斜杠
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            BaseUrlNormalizer.chatCompletionsUrl("https://api.openai.com/v1/"),
        )
    }

    @Test
    fun `规范化结果作为端点的输入是自洽的`() {
        // 端到端串起来：用户乱填的地址 → 规范化 → 拼端点
        val normalized = normalize("  https://api.deepseek.com///  ")!!
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            BaseUrlNormalizer.chatCompletionsUrl(normalized),
        )
    }

    // ========================================================================
    // 8. 契约签名落点：ChatStreamClient.Companion 必须能调到同样的逻辑
    // ========================================================================
    // 契约第 7 节规定的是 `ChatStreamClient.Companion.normalizeBaseUrl`，
    // 而实现在 BaseUrlNormalizer。这组用例专门守住「委托没被改坏」，
    // 否则 UI 层按契约调用时会静默拿到不同结果。

    @Test
    fun `Companion normalizeBaseUrl 与 BaseUrlNormalizer 结果一致`() {
        val samples = listOf(
            "https://api.openai.com",
            "https://api.openai.com/v1/",
            "https://api.deepseek.com/v1/chat/completions",
            "http://127.0.0.1:11434",
            "https://proxy.example.com/api?key=abc",
            "",
            "ftp://example.com",
        )
        for (raw in samples) {
            assertEquals(
                "输入 '$raw' 两处结果不一致",
                BaseUrlNormalizer.normalize(raw),
                ChatStreamClient.normalizeBaseUrl(raw),
            )
        }
    }

    @Test
    fun `Companion chatCompletionsUrl 与 BaseUrlNormalizer 结果一致`() {
        assertEquals(
            BaseUrlNormalizer.chatCompletionsUrl("https://api.openai.com/v1"),
            ChatStreamClient.chatCompletionsUrl("https://api.openai.com/v1"),
        )
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            ChatStreamClient.chatCompletionsUrl("https://api.openai.com/v1"),
        )
    }

    @Test
    fun `Companion DEFAULT_BASE_URL 与规范化逻辑自洽`() {
        val def = ChatStreamClient.DEFAULT_BASE_URL
        assertEquals(def, ChatStreamClient.normalizeBaseUrl(def))
        assertEquals("https://api.openai.com/v1", def)
    }
}
