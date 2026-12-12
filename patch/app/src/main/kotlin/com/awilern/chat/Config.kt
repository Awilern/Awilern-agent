// ============================================================================
// Config.kt —— 全项目唯一的配置读取入口
// ============================================================================
// 设计原则：
//   1. 所有「可填的值」集中在这里读，源码别处不许硬编码
//   2. 优先读 buildConfigField，为空时回落到 res/values/app_config.xml
//      —— 这样既支持「编译期注入」（CI/多环境），也支持「改资源文件」（普通用户）
//   3. 缺配置时给安全的默认值，而不是崩溃
//
// ⚠️ 安全提示：
//   buildConfigField 的值会明文进 APK，可被 `strings` 命令提取。
//   所以这里【只放非敏感配置】（端点、群号、客户端 ID）。
//   用户自己的 API Key 走运行时输入 + Keystore 加密，绝不进这里。
// ============================================================================

package com.awilern.chat

import android.content.Context

object Config {

    private lateinit var appContext: Context

    /** 必须在 Application.onCreate 里最先调用 */
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    // ------------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------------

    /** 读字符串资源，失败返回空串（不抛异常，防止资源缺失导致启动崩溃） */
    private fun str(resName: String): String = runCatching {
        val id = appContext.resources.getIdentifier(resName, "string", appContext.packageName)
        if (id == 0) "" else appContext.getString(id)
    }.getOrDefault("")

    private fun bool(resName: String, def: Boolean): Boolean = runCatching {
        val id = appContext.resources.getIdentifier(resName, "bool", appContext.packageName)
        if (id == 0) def else appContext.resources.getBoolean(id)
    }.getOrDefault(def)

    /** 非空优先：buildConfig 有值就用，否则用资源，都空则用兜底 */
    private fun pick(bc: String, res: String, fallback: String = ""): String =
        bc.ifBlank { res }.ifBlank { fallback }

    // ========================================================================
    // DSH 登录
    // ========================================================================
    // 关于端点的现状说明（重要，别以为是没写完）：
    //   DeepSeek Harness 目前没有公开的 OAuth 服务。本项目默认指向自带的
    //   静态中转页（docs/dsh-auth-relay/index.html），走「直发 token」模式。
    //   将来有官方端点了，只改这里三处配置，App 代码零改动。
    // ========================================================================

    /** 浏览器要打开的授权页地址 */
    val dshAuthorizeUrl: String
        get() = pick(BuildConfig.DSH_AUTHORIZE_URL, str("dsh_authorize_url"))

    /** 用 code 换 token 的接口地址。直发 token 模式下可为空 */
    val dshTokenUrl: String
        get() = pick(BuildConfig.DSH_TOKEN_URL, str("dsh_token_url"))

    /** 客户端标识 */
    val dshClientId: String
        get() = pick(BuildConfig.DSH_CLIENT_ID, str("dsh_client_id"), "awilern-android")

    /**
     * 回调地址。必须与 AndroidManifest 里的 <data> 完全一致，
     * 否则系统不会把回调交给本 App。
     */
    val dshRedirectUri: String
        get() = pick(BuildConfig.DSH_REDIRECT_URI, str("dsh_redirect_uri"), "dshagent://auth/callback")

    /** 申请的权限范围 */
    val dshScope: String
        get() = pick(BuildConfig.DSH_SCOPE, str("dsh_scope"), "openid profile")

    /**
     * DSH 登录入口是否显示。
     *
     * 默认 false —— 因为 DeepSeek Harness 目前没有公开的 OAuth 授权端点，
     * 登录链路虽然实现完整（PKCE + state 校验 + 加密持久化），但没有真实
     * 授权页可打开，放出来用户只会看到「点了没反应」。
     *
     * 拿到真实端点之后要启用登录，改两处：
     *   1. app_config.xml 填 dsh_authorize_url / dsh_token_url / dsh_client_id
     *   2. 把下面的返回值改成 true（或加个 buildConfig 开关）
     *
     * 代码不用动，登录模块（auth/ 目录）一直是完整的。
     */
    val dshLoginEnabled: Boolean
        get() = false

    /**
     * 回调模式：
     *   true  → 回调里直接带 access_token，不做换码请求（中转页方案）
     *   false → 标准 OAuth2，用 code 去 dshTokenUrl 换（自建服务）
     */
    val dshDirectTokenCallback: Boolean
        get() {
            // buildConfig 默认 true，且没有「未设置」的表达；
            // 所以优先看资源文件（用户可改），资源缺失再看 buildConfig
            val resId = runCatching {
                appContext.resources.getIdentifier("dsh_direct_token", "bool", appContext.packageName)
            }.getOrDefault(0)
            return if (resId != 0) appContext.resources.getBoolean(resId)
            else BuildConfig.DSH_DIRECT_TOKEN
        }

    // ========================================================================
    // 社群
    // ========================================================================

    /** QQ 群号，只填数字 */
    val qqGroupNumber: String
        get() = pick("", str("community_qq_group"))

    /** TG 群组完整链接 */
    val tgGroupUrl: String
        get() = pick("", str("community_tg_url"))

    // ========================================================================
    // 打赏
    // ========================================================================

    val donateTitle: String
        get() = pick("", str("donate_title"), "支持开发")

    val donateDescription: String
        get() = pick("", str("donate_description"))

    /** 收款码资源名（不带扩展名），由 UI 层用 getIdentifier 解析 */
    val donateQrResName: String
        get() = pick("", str("donate_qr_res"), "donate_qr")

    // ========================================================================
    // 默认会话参数（用户可在设置页覆盖）
    // ========================================================================

    val defaultBaseUrl: String
        get() = pick("", str("default_base_url"), "https://api.openai.com/v1")

    val defaultModel: String
        get() = pick("", str("default_model"), "gpt-4o-mini")

    // ========================================================================
    // 启动自检：把关键配置的状态打出来（不含敏感值），排查「登录点了没反应」用
    // ========================================================================
    fun dumpForDiagnostics(): String = buildString {
        appendLine("=== Awilern 配置自检 ===")
        appendLine("authorizeUrl = ${Logx.redactUrl(dshAuthorizeUrl)}")
        appendLine("tokenUrl     = ${Logx.redactUrl(dshTokenUrl.ifBlank { "(空)" })}")
        appendLine("clientId     = $dshClientId")
        appendLine("redirectUri  = $dshRedirectUri")
        appendLine("directToken  = $dshDirectTokenCallback")
        appendLine("qqGroup      = ${if (qqGroupNumber.isBlank()) "(未配置)" else "已配置"}")
        appendLine("tgUrl        = ${if (tgGroupUrl.isBlank()) "(未配置)" else "已配置"}")
        appendLine("baseUrl      = $defaultBaseUrl")
    }
}
