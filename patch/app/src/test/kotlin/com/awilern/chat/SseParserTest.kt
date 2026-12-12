// ============================================================================
// SseParserTest.kt —— SSE 解析的边界情况
// ============================================================================
// 覆盖契约第 15 节点名的全部场景，外加真实中转站里遇到过的畸形输入。
// 每条断言都检查**具体内容**（不是只 assertNotNull），因为 SSE 解析的正确性
// 恰恰体现在「这一行的文本到底该被取成什么、该被丢掉还是该报错」。
//
// 注意：本文件不 import 任何 android.* —— SseParser 是纯 JVM 代码，
// 这些用例在 ./gradlew test 里直接跑，不需要设备。
// ============================================================================

package com.awilern.chat

import com.awilern.chat.data.chat.SseParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SseParserTest {

    // ========================================================================
    // 1. content 为字符串
    // ========================================================================

    @Test
    fun `字符串 content 解析成文本增量`() {
        val json = """{"choices":[{"delta":{"content":"你好"},"index":0}]}"""
        val chunk = SseParser.extractDelta(json)

        assertTrue("应为 Text，实际是 $chunk", chunk is SseParser.Chunk.Text)
        chunk as SseParser.Chunk.Text
        assertEquals("你好", chunk.text)
        // 字符串形态下没有 reasoning 字段，必须为 null 而不是空串 ——
        // UI 靠 null 判断「这不是思考过程」，空串会误判。
        assertNull(chunk.reasoning)
    }

    @Test
    fun `delta 里只有 role 没有 content 时忽略`() {
        // 真实首包长这样：{"delta":{"role":"assistant","content":""}}
        val json = """{"choices":[{"delta":{"role":"assistant","content":""}}]}"""
        val chunk = SseParser.extractDelta(json)

        assertEquals(SseParser.Chunk.Ignored, chunk)
    }

    @Test
    fun `完全没有 content 字段时忽略`() {
        val json = """{"choices":[{"delta":{"role":"assistant"},"finish_reason":"stop"}]}"""
        assertEquals(SseParser.Chunk.Ignored, SseParser.extractDelta(json))
    }

    // ========================================================================
    // 2. content 为数组（多模态 / 部分中转）
    // ========================================================================

    @Test
    fun `数组 content 把各文本分片拼起来`() {
        val json = """{"choices":[{"delta":{"content":[{"type":"text","text":"AB"},{"type":"text","text":"CD"}]}}]}"""
        val chunk = SseParser.extractDelta(json)

        assertTrue(chunk is SseParser.Chunk.Text)
        assertEquals("ABCD", (chunk as SseParser.Chunk.Text).text)
    }

    @Test
    fun `数组 content 跳过非 text 类型的元素`() {
        // 工具调用分片不该混进正文，否则用户会在回答里看到一段 JSON。
        val json = """{"choices":[{"delta":{"content":[
            {"type":"text","text":"答案"},
            {"type":"tool_use","text":"{\"x\":1}"}
        ]}}]}"""
        val chunk = SseParser.extractDelta(json)

        assertTrue(chunk is SseParser.Chunk.Text)
        assertEquals("答案", (chunk as SseParser.Chunk.Text).text)
    }

    @Test
    fun `数组 content 里的裸字符串元素也被收下`() {
        val json = """{"choices":[{"delta":{"content":["a","b"]}}]}"""
        val chunk = SseParser.extractDelta(json)
        assertTrue(chunk is SseParser.Chunk.Text)
        assertEquals("ab", (chunk as SseParser.Chunk.Text).text)
    }

    // ========================================================================
    // 3. reasoning（DeepSeek / 部分中转）
    // ========================================================================

    @Test
    fun `reasoning_content 被识别为思考增量`() {
        val json = """{"choices":[{"delta":{"reasoning_content":"让我想想"}}]}"""
        val chunk = SseParser.extractDelta(json)

        assertTrue(chunk is SseParser.Chunk.Text)
        chunk as SseParser.Chunk.Text
        assertEquals("让我想想", chunk.reasoning)
        // 思考增量时正文为空串（不是 null），UI 据此只更新折叠块
        assertEquals("", chunk.text)
    }

    @Test
    fun `reasoning 字段名也认 - OpenAI o 系列与中转`() {
        val json = """{"choices":[{"delta":{"reasoning":"推理中"}}]}"""
        val chunk = SseParser.extractDelta(json)
        assertTrue(chunk is SseParser.Chunk.Text)
        assertEquals("推理中", (chunk as SseParser.Chunk.Text).reasoning)
    }

    @Test
    fun `reasoning 写成对象时取 content`() {
        val json = """{"choices":[{"delta":{"reasoning":{"content":"对象里的推理"}}}]}"""
        val chunk = SseParser.extractDelta(json)
        assertTrue(chunk is SseParser.Chunk.Text)
        assertEquals("对象里的推理", (chunk as SseParser.Chunk.Text).reasoning)
    }

    @Test
    fun `正文与思考同时存在时两者都带上`() {
        val json = """{"choices":[{"delta":{"content":"答","reasoning_content":"思"}}]}"""
        val chunk = SseParser.extractDelta(json)
        assertTrue(chunk is SseParser.Chunk.Text)
        chunk as SseParser.Chunk.Text
        assertEquals("答", chunk.text)
        assertEquals("思", chunk.reasoning)
    }

    // ========================================================================
    // 4. [DONE] 与行前缀
    // ========================================================================

    @Test
    fun `data 加 DONE 解析为 Done`() {
        assertEquals(SseParser.Chunk.Done, SseParser.parseLine("data: [DONE]"))
    }

    @Test
    fun `DONE 容忍多余空格与大小写变体`() {
        // 有的网关发 "data:[DONE]"（无空格），有的发 "data:  [done]"
        assertEquals(SseParser.Chunk.Done, SseParser.parseLine("data:[DONE]"))
        assertEquals(SseParser.Chunk.Done, SseParser.parseLine("data:   [done]"))
    }

    @Test
    fun `带中文内容的 data 行走通整条链路`() {
        val line = """data: {"choices":[{"delta":{"content":"段"}}]}"""
        val chunk = SseParser.parseLine(line)
        assertTrue(chunk is SseParser.Chunk.Text)
        assertEquals("段", (chunk as SseParser.Chunk.Text).text)
    }

    @Test
    fun `行尾 CRLF 被正确剥掉`() {
        // okio 的 readUtf8Line 会去掉 \r，但契约要求解析器自己也容忍
        val chunk = SseParser.parseLine("data: [DONE]\r\n")
        assertEquals(SseParser.Chunk.Done, chunk)
    }

    @Test
    fun `空行与纯空白行忽略`() {
        assertEquals(SseParser.Chunk.Ignored, SseParser.parseLine(""))
        assertEquals(SseParser.Chunk.Ignored, SseParser.parseLine("   "))
        assertEquals(SseParser.Chunk.Ignored, SseParser.parseLine("\t"))
    }

    @Test
    fun `event 与 id 字段忽略`() {
        assertEquals(SseParser.Chunk.Ignored, SseParser.parseLine("event: message"))
        assertEquals(SseParser.Chunk.Ignored, SseParser.parseLine("id: 42"))
        assertEquals(SseParser.Chunk.Ignored, SseParser.parseLine("retry: 1000"))
    }

    @Test
    fun `冒号注释行忽略`() {
        // 网关保活常用 ": ping" / ":keep-alive"
        assertEquals(SseParser.Chunk.Ignored, SseParser.parseLine(": ping"))
        assertEquals(SseParser.Chunk.Ignored, SseParser.parseLine(":keep-alive"))
    }

    @Test
    fun `空的 data 行忽略`() {
        assertEquals(SseParser.Chunk.Ignored, SseParser.parseLine("data:"))
        assertEquals(SseParser.Chunk.Ignored, SseParser.parseLine("data:   "))
    }

    @Test
    fun `未知行不解析出内容`() {
        assertEquals(SseParser.Chunk.Ignored, SseParser.parseLine("这不是 SSE"))
        assertEquals(SseParser.Chunk.Ignored, SseParser.parseLine("{纯 JSON 但没 data 前缀}"))
    }

    // ========================================================================
    // 5. error 对象 / 字符串
    // ========================================================================

    @Test
    fun `error 为对象时取 message`() {
        val json = """{"error":{"message":"Incorrect API key provided","type":"invalid_request_error"}}"""
        val chunk = SseParser.extractDelta(json)

        assertTrue("应为 ErrorBody，实际是 $chunk", chunk is SseParser.Chunk.ErrorBody)
        assertEquals(
            "Incorrect API key provided",
            (chunk as SseParser.Chunk.ErrorBody).message,
        )
    }

    @Test
    fun `error 为字符串时直接用`() {
        val json = """{"error":"额度已用尽"}"""
        val chunk = SseParser.extractDelta(json)
        assertTrue(chunk is SseParser.Chunk.ErrorBody)
        assertEquals("额度已用尽", (chunk as SseParser.Chunk.ErrorBody).message)
    }

    @Test
    fun `error 无 message 字段时也给可读文案`() {
        val json = """{"error":{"code":500}}"""
        val chunk = SseParser.extractDelta(json)
        assertTrue(chunk is SseParser.Chunk.ErrorBody)
        // 不能是空串，否则 UI 会显示一个空白错误框
        assertTrue(
            "message 不应为空",
            (chunk as SseParser.Chunk.ErrorBody).message.isNotBlank(),
        )
    }

    @Test
    fun `错误优先于 choices 判断`() {
        // 出错时通常没有 choices；若先判 choices 就会把错误静默成 Ignored，
        // 用户看到的是「回复为空」而不是真正的错误原因。
        val json = """{"error":{"message":"bad"},"choices":[]}"""
        val chunk = SseParser.extractDelta(json)
        assertTrue(chunk is SseParser.Chunk.ErrorBody)
        assertEquals("bad", (chunk as SseParser.Chunk.ErrorBody).message)
    }

    // ========================================================================
    // 6. choices 为空 / 缺失
    // ========================================================================

    @Test
    fun `空 choices 忽略`() {
        // stream_options.include_usage 的用量尾包长这样
        val json = """{"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5}}"""
        assertEquals(SseParser.Chunk.Ignored, SseParser.extractDelta(json))
    }

    @Test
    fun `缺 choices 字段时忽略`() {
        assertEquals(SseParser.Chunk.Ignored, SseParser.extractDelta("""{"id":"x"}"""))
    }

    @Test
    fun `choices 不是数组时忽略而不抛异常`() {
        assertEquals(SseParser.Chunk.Ignored, SseParser.extractDelta("""{"choices":"oops"}"""))
        assertEquals(SseParser.Chunk.Ignored, SseParser.extractDelta("""{"choices":{}}"""))
    }

    @Test
    fun `完全非法的 JSON 忽略而不抛异常`() {
        // 流式解析最怕「一行畸形干掉整段回复」，必须静默忽略
        assertEquals(SseParser.Chunk.Ignored, SseParser.extractDelta("{坏 JSON"))
        assertEquals(SseParser.Chunk.Ignored, SseParser.extractDelta(""))
        assertEquals(SseParser.Chunk.Ignored, SseParser.extractDelta("null"))
        assertEquals(SseParser.Chunk.Ignored, SseParser.extractDelta("[1,2,3]"))
    }

    // ========================================================================
    // 7. message 兜底（伪流式代理）
    // ========================================================================

    @Test
    fun `没有 delta 时用 message 兜底`() {
        // 有些代理号称流式，实际一次性返回完整 message
        val json = """{"choices":[{"message":{"role":"assistant","content":"完整回答"}}]}"""
        val chunk = SseParser.extractDelta(json)
        assertTrue(chunk is SseParser.Chunk.Text)
        assertEquals("完整回答", (chunk as SseParser.Chunk.Text).text)
    }

    // ========================================================================
    // 8. extractFullResponse（非流式兜底）
    // ========================================================================

    @Test
    fun `extractFullResponse 取 message content`() {
        val json = """{"choices":[{"message":{"role":"assistant","content":"完整文本"}}]}"""
        assertEquals("完整文本", SseParser.extractFullResponse(json))
    }

    @Test
    fun `extractFullResponse 兼容 choices 里的 text 字段`() {
        val json = """{"choices":[{"text":"老接口文本"}]}"""
        assertEquals("老接口文本", SseParser.extractFullResponse(json))
    }

    @Test
    fun `extractFullResponse 取不到时返回 null`() {
        assertNull(SseParser.extractFullResponse("""{"choices":[]}"""))
        assertNull(SseParser.extractFullResponse("""{"error":"x"}"""))
        assertNull(SseParser.extractFullResponse("坏 JSON"))
        // 注意：是 null 而不是空串 —— 调用方靠这个区分「结构不对」与「内容为空」
    }
}
