// ============================================================================
// BaseUrlNormalizer.kt —— 接口地址规范化（纯函数，可单测）
// ============================================================================
// 为什么单独抽出来：
//   这段逻辑原本在 ChatStreamClient 的 companion 里，而那个类依赖 OkHttp。
//   一旦测试要引用它，就得把整个 OkHttp 拖进测试 classpath，纯逻辑单测
//   也就变成了「半个集成测试」。
//
//   抽到独立文件后：只依赖 java.net.URI，能在纯 JVM 环境直接跑单测，
//   也让「地址怎么算」这件事有了唯一可查的实现。
//
// 为什么需要规范化（用户输入的各种写法）：
//   https://api.openai.com            → https://api.openai.com/v1
//   https://api.openai.com/v1/        → https://api.openai.com/v1
//   https://api.openai.com/v1/chat/completions → https://api.openai.com/v1
//   https://x.com/api?key=1           → https://x.com/api/v1?key=1
//   http://192.168.1.10:11434         → http://192.168.1.10:11434/v1
//
// 安全考量：
//   只接受 http / https。显式拒绝 file: / content: / javascript: /
//   intent: 等 scheme —— 否则用户被诱导填入特制地址时，带密钥的请求会被
//   发到本地文件或交给别的应用处理。
// ============================================================================

package com.awilern.chat.data.chat

import java.net.URI

object BaseUrlNormalizer {

    /**
     * 版本段识别：纯数字、或 v 加数字（v1 / v2 / v1beta / 1）。
     *
     * 为什么不能简单地「有 /v1 就不补」：
     *   ".../v1beta" 也算版本段，不该再补成 "/v1beta/v1"；
     *   但 ".../api" 不是，应补成 "/api/v1"。
     */
    private val VERSION_SEGMENT = Regex("""^v?\d+[a-zA-Z0-9]*$""", RegexOption.IGNORE_CASE)

    /** 完整端点后缀，用户贴整个端点时去掉它 */
    private const val ENDPOINT_SUFFIX = "/chat/completions"

    /** 默认根地址：与 AppSettings 默认值保持一致 */
    const val DEFAULT_BASE_URL: String = "https://api.openai.com/v1"

    /**
     * 规范化根地址。
     *
     * @return 规范化的地址；无法修复时返回 null（调用方据此给出可读错误）
     */
    fun normalize(raw: String): String? {
        // ---- 1. 剔除空白与零宽字符 ----
        // 用户从网页/聊天软件复制地址时常带上零宽空格、不换行空格。
        // 这些字符肉眼不可见，却能直接让 OkHttp 抛 "unexpected char"。
        var s = raw.trim().filterNot { it.isWhitespace() || it == '\u00A0' || it == '\u200B' }
        if (s.isEmpty()) return null

        // ---- 2. 拆出查询串与片段，只对路径部分做规范化 ----
        // 关键：必须在补 /v1 **之前**把 ?query 切走。
        // 否则 "https://x.com/api?key=1" 会被拼成 "https://x.com/api?key=1/v1"，
        // 把版本段塞进了查询串里 —— 一个隐蔽但会让请求彻底跑偏的 bug。
        val hashIndex = s.indexOf('#')
        val fragment = if (hashIndex >= 0) s.substring(hashIndex) else ""
        if (hashIndex >= 0) s = s.substring(0, hashIndex)

        val queryIndex = s.indexOf('?')
        val query = if (queryIndex >= 0) s.substring(queryIndex) else ""
        val path = if (queryIndex >= 0) s.substring(0, queryIndex) else s

        // ---- 3. 去掉路径尾部的所有斜杠 ----
        val trimmedPath = path.trimEnd('/')
        if (trimmedPath.isEmpty()) return null

        // ---- 4. scheme 与 host 校验（先校验，再动字符串）----
        // 提前拒绝 file: / content: / javascript: 等 scheme：
        // 避免用户被诱导把带密钥的请求发到本地文件或不期望的协议上。
        val uri = runCatching { URI(trimmedPath) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null

        // ---- 5. 容忍「贴了完整端点」----
        // ".../v1/chat/completions" → ".../v1"
        var basePath = trimmedPath
        if (basePath.endsWith(ENDPOINT_SUFFIX, ignoreCase = true)) {
            basePath = basePath.dropLast(ENDPOINT_SUFFIX.length).trimEnd('/')
            if (basePath.isEmpty()) return null
        }

        // ---- 6. 判断最后一段是不是版本段，决定要不要补 /v1 ----
        val lastSegment = basePath.substringAfterLast('/')
        if (!VERSION_SEGMENT.matches(lastSegment)) {
            basePath += "/v1"
        }

        // ---- 7. 拼回查询串与片段 ----
        val result = basePath + query + fragment

        // ---- 8. 二次校验：拼接后仍必须是合法 http(s) URL ----
        val check = runCatching { URI(result) }.getOrNull() ?: return null
        val checkScheme = check.scheme?.lowercase()
        if (checkScheme != "http" && checkScheme != "https") return null
        if (check.host.isNullOrBlank()) return null

        return result
    }

    /** 拼出聊天补全端点：「<规范化根地址>/chat/completions」 */
    fun chatCompletionsUrl(normalizedBaseUrl: String): String =
        normalizedBaseUrl.trimEnd('/') + ENDPOINT_SUFFIX
}
