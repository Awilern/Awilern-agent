// ============================================================================
// DshAuthModels.kt —— 账号与登录状态模型（纯数据，可 JVM 单测）
// ============================================================================
// 这个文件干什么：
//   定义「登录账号」[DshAccount] 与「登录状态机」[DshAuthState]，
//   以及序列化它们所需的 JSON 编解码。
//
// 为什么这样设计：
//   1. [DshAccount] 三个字段全部可空：真实世界里，中转页可能只回一个 name，
//      标准 OIDC 的 id_token 里未必带 email，自建服务更可能什么都不给。
//      用可空字段 + [displayName] 兜底链，比「缺字段就登录失败」宽容得多。
//   2. [displayName] 的兜底顺序 name → email → id → 「已登录 DSH」：
//      界面永远需要一个能显示的东西，这个函数保证它**永不为空**，
//      调用方不必再写 `?: "未知用户"` 这类重复兜底。
//   3. [initial] 取 displayName 首字符并大写：头像占位只用一个字符，
//      CJK 字符没有大小写概念，uppercaseChar 对它是恒等变换，安全。
//      用 codePointAt 而不是 first()，避免 emoji 之类的代理对被切成半个字符。
//   4. JSON 编解码用 kotlinx.serialization 手工构树，**不用 org.json**：
//      org.json 在 JVM 单测里是 Android 的桩实现（方法返回默认值/抛异常），
//      用它会让这个类无法满足「纯 JVM 可测」的硬要求。也不用 Gson（底座已删）。
//   5. [fromJson] 对任何畸形输入都返回 null 而不是抛异常：账号信息的来源是
//      外部（URL 参数 / token 响应），必须当作不可信输入处理。
//
// 安全考量：
//   - 本类**不包含**任何令牌字段。access_token / refresh_token 只在
//     DshAuthManager 内部流转并经 SecretBox 加密落盘，绝不进入 UI 可见的模型，
//     避免某个 UI 层的日志或状态打印意外带出凭据。
//   - [toJson] 的结果会被加密后才写盘（见 DshAuthManager），但即便如此，
//     也不往里面塞邮箱之外的多余信息 —— 数据最小化。
// ============================================================================

package com.awilern.chat.auth

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * 登录账号的展示信息。不含任何凭据。
 *
 * @param id 服务端的稳定用户标识（可空）
 * @param name 显示名（可空）
 * @param email 邮箱（可空）
 */
data class DshAccount(
    val id: String? = null,
    val name: String? = null,
    val email: String? = null,
) {

    /**
     * 界面上显示的名字。兜底链：name → email → id → "已登录 DSH"。
     *
     * 每一级都先 trim 并判空：服务端回 `"name": "  "` 这种空白串很常见，
     * 直接显示会得到一片空白，用户以为界面坏了。
     */
    val displayName: String
        get() {
            name?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            email?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            id?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            return "已登录 DSH"
        }

    /**
     * 头像占位用的首字符，大写。
     *
     * 用 codePointAt(0) 取完整码点再转 String：
     * 直接 displayName.first() 遇上 emoji（代理对）会拿到半个字符，
     * 渲染出来是「�」。虽然少见，但成本很低，顺手做对。
     */
    val initial: String
        get() {
            val text = displayName
            if (text.isEmpty()) return "D"
            val codePoint = text.codePointAt(0)
            val firstChar = String(Character.toChars(codePoint))
            return firstChar.uppercase()
        }

    /**
     * 序列化成 JSON 字符串（供加密落盘）。
     *
     * 空字段直接省略而不是写 null：省字节，也让落盘内容更易读。
     * 密码学意义上两者等价（整体会被 SecretBox 加密）。
     */
    fun toJson(): String = buildJsonObject {
        id?.takeIf { it.isNotBlank() }?.let { put("id", it) }
        name?.takeIf { it.isNotBlank() }?.let { put("name", it) }
        email?.takeIf { it.isNotBlank() }?.let { put("email", it) }
    }.toString()

    companion object {
        /**
         * 宽松 Json：账号 JSON 可能来自外部，字段会变。
         * 只解析需要的键，多余键忽略。
         */
        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        /**
         * 从 JSON 反序列化。
         *
         * @return 解析成功时返回 [DshAccount]（可能三个字段全空，那也有意义——
         *         表示「已登录但服务端没给资料」）；`raw` 为 null/空、不是 JSON 对象、
         *         或解析异常时返回 null。
         *
         * 区分「解析失败 → null」与「解析成功但无资料 → DshAccount()」很重要：
         * 前者说明本地密文坏了（该清空重登），后者说明登录是好的。
         */
        fun fromJson(raw: String?): DshAccount? {
            if (raw.isNullOrBlank()) return null

            val obj = runCatching {
                json.parseToJsonElement(raw) as? JsonObject
            }.getOrNull() ?: return null

            fun str(key: String): String? =
                (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

            return DshAccount(
                id = str("id"),
                name = str("name"),
                email = str("email"),
            )
        }
    }
}

/**
 * 登录状态机。
 *
 * 用 sealed interface 而不是「一个带布尔字段的 data class」：
 * UI 的 when 分支必须是穷尽的，否则将来加状态时会有界面忘记处理。
 * 每个状态携带的载荷不同（LoggedIn 带账号与过期时间、Error 带文案），
 * 用密封类型是唯一能把「载荷与状态绑定」的做法。
 */
sealed interface DshAuthState {

    /** 未登录 */
    data object LoggedOut : DshAuthState

    /** 正在拉起浏览器 / 正在换 token */
    data object LoggingIn : DshAuthState

    /**
     * 已登录。
     * @param expiresAt 令牌过期时间（毫秒时间戳）；null 表示服务端没给有效期
     *                  （例如把长期 API Key 当 token 用的中转方案）
     */
    data class LoggedIn(val account: DshAccount, val expiresAt: Long?) : DshAuthState

    /** 登录失败 [message] 必须是中文可读文案 */
    data class Error(val message: String) : DshAuthState
}

/**
 * 登录端点配置。
 *
 * @param authorizeUrl 浏览器要打开的授权页
 * @param tokenUrl 用 code 换 token 的端点；直发 token 模式下可留空
 * @param clientId 公开客户端标识
 * @param redirectUri 回调地址，必须与 AndroidManifest 的 intent-filter 一致
 * @param scope 申请的权限范围
 * @param directTokenCallback
 *        true  = 回调 URL 里直接带 access_token（静态中转页方案，默认）
 *        false = 标准 OAuth2 授权码 + PKCE，用 code 去 tokenUrl 换
 */
data class DshAuthConfig(
    val authorizeUrl: String,
    val tokenUrl: String,
    val clientId: String,
    val redirectUri: String,
    val scope: String = "openid profile",
    val directTokenCallback: Boolean = true,
)
