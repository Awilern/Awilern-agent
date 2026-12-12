// ============================================================================
// ChatRequestBuilderTest.kt —— 提示词拼接与 system 注入
// ============================================================================
// 覆盖契约第 15 节：多模板顺序、空内容过滤、超长截断、maxChars<=0、
// build 注入位置。断言都针对**具体字符串**，因为拼接规则错一个字符
// （比如多一个换行、截断标记位置不对）就会让模型行为变化。
// ============================================================================

package com.awilern.chat

import com.awilern.chat.data.chat.ChatMessage
import com.awilern.chat.data.chat.ChatRequestBuilder
import com.awilern.chat.data.chat.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatRequestBuilderTest {

    private fun msg(role: Role, content: String, id: String = "m-$content") = ChatMessage(
        id = id,
        role = role,
        content = content,
        createdAt = 1000L,
    )

    // ========================================================================
    // buildSystemBlock
    // ========================================================================

    @Test
    fun `多条提示词按顺序用两个换行连接`() {
        val block = ChatRequestBuilder.buildSystemBlock(
            listOf("你是助手", "回答要简洁", "不要编造"),
            maxChars = 8000,
        )
        assertEquals("你是助手\n\n回答要简洁\n\n不要编造", block)
    }

    @Test
    fun `空白项被过滤`() {
        val block = ChatRequestBuilder.buildSystemBlock(
            listOf("第一条", "   ", "", "\n\n", "第二条"),
            maxChars = 8000,
        )
        // 中间那些空白项不该留下多余的 \n\n
        assertEquals("第一条\n\n第二条", block)
    }

    @Test
    fun `每条都 trim 后拼接`() {
        val block = ChatRequestBuilder.buildSystemBlock(
            listOf("  甲  ", "\n乙\n"),
            maxChars = 8000,
        )
        assertEquals("甲\n\n乙", block)
    }

    @Test
    fun `全空输入返回 null`() {
        assertNull(ChatRequestBuilder.buildSystemBlock(emptyList(), 8000))
        assertNull(ChatRequestBuilder.buildSystemBlock(listOf("", "  ", "\n"), 8000))
    }

    @Test
    fun `maxChars 为 0 或负数视为不限制`() {
        val long = "x".repeat(1000)
        val prompts = listOf(long, long)

        assertEquals(2000 + 2, ChatRequestBuilder.buildSystemBlock(prompts, 0)!!.length)
        assertEquals(2000 + 2, ChatRequestBuilder.buildSystemBlock(prompts, -1)!!.length)
    }

    @Test
    fun `超长时从尾部截断并追加中文标记`() {
        val prompts = listOf("A".repeat(600), "B".repeat(600))
        val block = ChatRequestBuilder.buildSystemBlock(prompts, 500)!!

        val mark = "\n\n…（system prompt 已截断）"
        assertTrue("必须带截断标记", block.endsWith(mark))
        // 保留的是开头：截断后正文部分应当仍是连续的 A
        val body = block.removeSuffix(mark)
        assertEquals("正文应全是 A", body, "A".repeat(body.length))
        assertTrue("正文不该为空", body.isNotEmpty())
        // 硬约束：绝不能超过 maxChars —— 某些服务端超限直接 400
        assertEquals("必须正好用满上限", 500, block.length)
        assertTrue("实际长度 ${block.length} 超过上限 500", block.length <= 500)
    }

    @Test
    fun `恰好等于上限时不截断`() {
        val exact = "A".repeat(500)
        val block = ChatRequestBuilder.buildSystemBlock(listOf(exact), 500)!!
        assertEquals(exact, block)
        assertTrue("不该出现截断标记", !block.contains("已截断"))
    }

    @Test
    fun `上限比截断标记还短时仍不超限`() {
        // 极端边界：maxChars=10，比标记本身（12 字）还短。
        // 优先保证「绝不超限」，此时只裸截，不加标记。
        val block = ChatRequestBuilder.buildSystemBlock(listOf("A".repeat(100)), 10)!!
        assertEquals(10, block.length)
        assertEquals("A".repeat(10), block)
    }

    @Test
    fun `单条恰好超一点也走截断`() {
        val block = ChatRequestBuilder.buildSystemBlock(listOf("A".repeat(120)), 100)!!
        assertTrue(block.length <= 100)
        assertTrue(block.endsWith("…（system prompt 已截断）"))
    }

    // ========================================================================
    // build —— system 注入位置
    // ========================================================================

    @Test
    fun `system 消息插在历史最前面`() {
        val history = listOf(
            msg(Role.USER, "你好"),
            msg(Role.ASSISTANT, "你好呀"),
            msg(Role.USER, "再说一句"),
        )
        val result = ChatRequestBuilder.build(
            systemBlock = "你是助手",
            history = history,
            now = 12345L,
        )

        assertEquals(4, result.size)
        assertEquals(Role.SYSTEM, result[0].role)
        assertEquals("你是助手", result[0].content)
        // id 规则：sys-<时间戳>，便于日志里认出是本地注入的
        assertEquals("sys-12345", result[0].id)
        assertEquals(12345L, result[0].createdAt)

        // 后续历史原样保留，顺序不变
        assertEquals("你好", result[1].content)
        assertEquals(Role.USER, result[1].role)
        assertEquals("你好呀", result[2].content)
        assertEquals(Role.ASSISTANT, result[2].role)
        assertEquals("再说一句", result[3].content)
    }

    @Test
    fun `history 内容与顺序完全不变`() {
        val history = listOf(
            msg(Role.USER, "一"),
            msg(Role.ASSISTANT, "二"),
            msg(Role.USER, "三"),
        )
        val result = ChatRequestBuilder.build("sys", history, now = 1L)
        // 去掉首条注入后，必须与原始列表逐字段相等
        assertEquals(history, result.drop(1))
    }

    @Test
    fun `systemBlock 为 null 时原样返回历史`() {
        val history = listOf(msg(Role.USER, "只有用户"))
        val result = ChatRequestBuilder.build(null, history, now = 1L)
        assertEquals(1, result.size)
        assertEquals(history, result)
    }

    @Test
    fun `systemBlock 为空串时不注入`() {
        // 空串若被注入，会变成 content="" 的 system 消息，
        // 部分服务端会报 "message content must not be empty"
        val history = listOf(msg(Role.USER, "x"))
        val result = ChatRequestBuilder.build("", history, now = 1L)
        assertEquals(1, result.size)
        assertEquals(Role.USER, result[0].role)
    }

    @Test
    fun `空历史时只注入 system`() {
        val result = ChatRequestBuilder.build("sys", emptyList(), now = 7L)
        assertEquals(1, result.size)
        assertEquals(Role.SYSTEM, result[0].role)
        assertEquals("sys-7", result[0].id)
    }

    @Test
    fun `不修改传入的历史列表`() {
        // build 必须返回新列表：调用方可能持有原列表（比如仍在 UI 状态里）
        val history = mutableListOf(msg(Role.USER, "原"))
        ChatRequestBuilder.build("sys", history, now = 1L)

        assertEquals(1, history.size)
        assertEquals(Role.USER, history[0].role)
    }

    // ========================================================================
    // 消息工厂
    // ========================================================================

    @Test
    fun `userMessage 生成 USER 角色且内容原样`() {
        val m = ChatRequestBuilder.userMessage("  带空格的内容  ", now = 999L)
        assertEquals(Role.USER, m.role)
        // 用户输入不做 trim：换行与缩进可能是有意的
        assertEquals("  带空格的内容  ", m.content)
        assertEquals(999L, m.createdAt)
        assertNotNull(m.id)
        assertTrue("id 应非空", m.id.isNotEmpty())
    }

    @Test
    fun `userMessage 每次生成不同 id`() {
        val a = ChatRequestBuilder.userMessage("同内容")
        val b = ChatRequestBuilder.userMessage("同内容")
        assertTrue("两次生成的 id 不应相同", a.id != b.id)
    }

    @Test
    fun `assistantPlaceholder 正文为空且 role 正确`() {
        val m = ChatRequestBuilder.assistantPlaceholder(now = 5L)
        assertEquals(Role.ASSISTANT, m.role)
        assertEquals("", m.content)
        assertNull(m.error)
        assertEquals(5L, m.createdAt)
    }

    @Test
    fun `assistantPlaceholder 可带失败文案`() {
        val m = ChatRequestBuilder.assistantPlaceholder(error = "网络错误")
        assertEquals("网络错误", m.error)
        assertEquals("", m.content)
    }
}
