// ============================================================================
// Logx.kt —— 统一日志与脱敏工具
// ============================================================================
// 为什么需要它：
//   1. 日志里最容易泄漏凭据。一个「顺手」的 Log.d("req", jsonBody) 就可能把
//      API Key 打进 logcat，而 logcat 在部分 ROM 上对同用户的其他 App 可见。
//   2. 发布构建必须彻底关掉详细日志（BuildConfig.VERBOSE_LOG = false）。
//
// 用法约定：
//   Logx.d("Chat", "stream start")              ← 可以，不含敏感信息
//   Logx.d("Chat", "key=${Logx.redact(key)}")   ← 含敏感信息时必须先脱敏
//   Logx.d("Http", request.body)                ← ❌ 绝对不要直接打请求体
// ============================================================================

package com.awilern.chat

import android.util.Log

object Logx {

    /** 由 BuildConfig 控制；debug 为 true，release 为 false */
    var enabled: Boolean = BuildConfig.VERBOSE_LOG

    private const val PREFIX = "Awilern"

    /**
     * 详细日志。发布构建下由 proguard 的 assumenosideeffects 直接移除调用。
     */
    fun d(tag: String, msg: String) {
        if (enabled) Log.d("$PREFIX/$tag", msg)
    }

    /**
     * 警告日志。发布构建也保留（用于崩溃排查），但同样禁止传敏感内容。
     */
    fun w(tag: String, msg: String, t: Throwable? = null) {
        Log.w("$PREFIX/$tag", msg, t)
    }

    /**
     * 错误日志。保留。
     */
    fun e(tag: String, msg: String, t: Throwable? = null) {
        Log.e("$PREFIX/$tag", msg, t)
    }

    /**
     * 脱敏。
     *
     * 规则：长度 <= 8 时整串打码；否则保留前 4 位 + 后 2 位，中间打码。
     * 例：
     *   "sk-abcdefghijklmnop" → "sk-a***op (len=19)"
     *   ""                    → "(empty)"
     *   null                  → "(null)"
     *
     * 为什么保留一点点而不是全打码：
     *   排查时能判断「是不是同一个 key」「是不是用户填错了前缀」，
     *   但不足以还原出完整凭据。
     */
    fun redact(s: String?): String {
        if (s == null) return "(null)"
        if (s.isEmpty()) return "(empty)"
        val len = s.length
        if (len <= 8) return "***" + " (len=$len)"
        val head = s.take(4)
        val tail = s.takeLast(2)
        return "$head***$tail (len=$len)"
    }

    /**
     * URL 脱敏：去掉查询串（可能含 token），保留主机与路径。
     * 例：https://api.x.com/v1/chat?key=abc → https://api.x.com/v1/chat?...
     */
    fun redactUrl(url: String?): String {
        if (url == null) return "(null)"
        val q = url.indexOf('?')
        return if (q >= 0) url.take(q) + "?..." else url
    }
}
