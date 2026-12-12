// ============================================================================
// DshAuthManager.kt —— DSH 账号登录管理（OAuth2 + PKCE 与直发 token 两种模式）
// ============================================================================
// 这个文件干什么：
//   1. 生成带 PKCE 与 state 的授权 URL，交给浏览器打开；
//   2. 接收浏览器回来的深链回调，**按固定顺序**做六步校验；
//   3. 拿到 token 后加密落盘、解析账号信息、把状态机推到 LoggedIn；
//   4. 之后按需续期（refresh_token 或过期重登）。
//
// 为什么这样设计：
//   1. 两种模式共存（[DshAuthConfig.directTokenCallback]）：
//      DSH 目前没有公开 OAuth 服务，实际跑通用的是「静态中转页直接把 token
//      塞进回调」的方案；但将来有真端点时必须能切到标准授权码 + PKCE。
//      两条路径共享同一套 state 校验与落盘逻辑，只有「怎么拿到 token」不同。
//   2. 暂存参数（verifier / state / 下发时间）也**加密落盘**，不只在内存里：
//      用户从浏览器授权回来时，Android 很可能已经把 App 的进程杀掉重建了。
//      如果 state 只存内存，冷启动回来必然校验失败 —— 这是移动端 OAuth 最常见的坑。
//      落盘带 10 分钟 TTL，过期即作废，避免长期驻留的校验材料被滥用。
//   3. 回调校验的顺序**是被契约钉死的**（第 11 节），且这个顺序有安全含义：
//      先比 scheme/host（这 URL 是不是我的）→ 再比 state（是不是我发起的）
//      → 再查是否超时（还有效吗）→ 最后才看 error / 换 token。
//      顺序颠倒会导致「用别人的 state 触发错误分支」或「对过期请求发起 token 交换」。
//   4. [state] 用 StateFlow 而不是普通 Flow：AccountScreen 一进来就要有当前值，
//      不该等下一次变更。
//   5. 令牌只经 [SecretStore]（密文）落盘，明文只在函数局部变量里短暂存在。
//
// 安全考量（这个文件是全工程最敏感的）：
//   - state 比较必须用 [Pkce.constantTimeEquals]，不能用 ==（时序侧信道）。
//   - 校验失败时**绝不**发起 token 交换（否则等于帮攻击者完成一次换码）。
//   - 回调 URL 里的 access_token 只写进加密存储；日志里只出现脱敏形态。
//   - 自定义 scheme（dshagent://）本身无法验证调用方身份，任何 App 都能拉起它。
//     真正的防线是 state（攻击者不知道我们随机生成的 32 字符）。
//     这一点在下面 handleCallback 的注释里反复强调，因为是最容易搞错的地方。
//   - 不信任回调里的任何其他参数（如 `expires_in` 之外的自定义字段），
//     账号信息只在确实拿到 token 之后才解析，避免「伪造 account 参数就显示已登录」。
// ============================================================================

package com.awilern.chat.auth

import android.net.Uri
import com.awilern.chat.Logx
import com.awilern.chat.data.prefs.SecretStore
import com.awilern.chat.data.prefs.SettingsStore
import com.awilern.chat.data.security.SecretBox
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder

/**
 * 登录管理接口（见契约第 11 节）。
 */
interface DshAuthManager {

    val state: StateFlow<DshAuthState>

    /** App 启动时调用：读密文恢复登录态，并安排续期 */
    suspend fun init()

    /** 生成 PKCE 与 state 并暂存（10 分钟 TTL），返回要交给浏览器打开的 URL */
    suspend fun buildAuthorizeUrl(): String

    /**
     * 处理回调。
     * @return true 表示已消费（URL 属于本 App 且处理完毕），false 表示不归本模块管
     */
    suspend fun handleCallback(uri: Uri): Boolean

    /** 清除令牌与暂存参数，状态回 LoggedOut */
    suspend fun logout()

    /** 有效令牌；过期则尝试 refresh，失败返回 null 并转 LoggedOut */
    suspend fun freshAccessToken(): String?
}

/**
 * 具体实现。依赖注入见 AppGraph。
 *
 * @param config 端点配置（来自 app_config.xml）
 * @param settings 用于拿到 [SecretStore] 通道做密文落盘
 * @param secretBox 加密服务（经 SecretStore 间接使用；保留参数以便直接加解密暂存数据）
 * @param http 登录专用 OkHttpClient（超时比聊天短得多）
 * @param scope 应用级作用域（用于安排续期定时器）
 */
class DefaultDshAuthManager(
    private val config: DshAuthConfig,
    private val settings: SettingsStore,
    private val secretBox: SecretBox,
    private val http: OkHttpClient,
    private val scope: CoroutineScope,
) : DshAuthManager {

    private val _state = MutableStateFlow<DshAuthState>(DshAuthState.LoggedOut)
    override val state: StateFlow<DshAuthState> = _state.asStateFlow()

    /** 串行化「暂存参数的读改写」与「令牌落盘」，避免并发回调互相踩踏 */
    private val mutex = Mutex()

    /** 续期定时器；重新登录/登出时取消旧的，避免多个定时器叠加 */
    private var refreshJob: Job? = null

    /**
     * 密文存储通道。
     *
     * 契约把构造函数钉死成 5 个参数（没有 Context / File），所以只能通过
     * SettingsStore 的实现去拿。`as?` 拿不到时退化成内存 Map：
     * 功能照跑，只是重启后需要重新登录 —— 这是有意选择的降级，
     * 比「抛异常让 App 起不来」好得多（单测也会走这条路径）。
     */
    private val secretStore: SecretStore? = settings as? SecretStore

    /** 内存兜底（仅当 settings 不支持 SecretStore 时使用；内容不落盘） */
    private val memoryFallback = mutableMapOf<String, String>()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    // ========================================================================
    // 生命周期
    // ========================================================================

    /**
     * 恢复登录态。
     *
     * 流程：
     * 1. 读加密的令牌与账号信息；
     * 2. 没有令牌 → LoggedOut（这是首次启动的常态，不打 warning）；
     * 3. 有令牌 → 解析账号 → LoggedIn（**即使已过期**也先进 LoggedIn，
     *    再由续期逻辑处理：直接显示「未登录」会让用户误以为掉登录了，
     *    而实际上只是需要静默换一次 token）；
     * 4. 安排续期：过期前 2 分钟主动刷新。
     *
     * 被 AppGraph 在 IO 作用域里调用，不会阻塞主线程。
     */
    override suspend fun init() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val token = readSecret(KEY_ACCESS_TOKEN)
            val accountJson = readSecret(KEY_ACCOUNT)

            if (token.isNullOrBlank()) {
                _state.value = DshAuthState.LoggedOut
                return@withLock
            }

            val account = DshAccount.fromJson(accountJson) ?: DshAccount()
            val expiresAt = readSecret(KEY_EXPIRES_AT)?.toLongOrNull()

            _state.value = DshAuthState.LoggedIn(account = account, expiresAt = expiresAt)
            Logx.d(TAG, "init: 恢复登录态 account=${account.displayName} expired=${isExpired(expiresAt)}")
        }

        // 锁外安排定时器：scheduleRefresh 内部会读 state，持锁调用容易死锁。
        scheduleRefresh()
    }

    /**
     * 清除登录态。
     *
     * 所有密钥一起删：令牌、续期令牌、账号信息、过期时间、以及**暂存参数**。
     * 漏删 refresh_token 是最常见的隐私事故 —— 用户以为退出了，
     * 实际上还能被静默换回 access_token。
     */
    override suspend fun logout() {
        refreshJob?.cancel()
        refreshJob = null

        mutex.withLock {
            listOf(
                KEY_ACCESS_TOKEN,
                KEY_REFRESH_TOKEN,
                KEY_ACCOUNT,
                KEY_EXPIRES_AT,
                KEY_PENDING,
            ).forEach { writeSecret(it, null) }

            _state.value = DshAuthState.LoggedOut
        }
        Logx.d(TAG, "logout: 已清除全部令牌")
    }

    // ========================================================================
    // 发起授权
    // ========================================================================

    /**
     * 生成授权 URL。
     *
     * 参数清单（标准 OAuth2 + PKCE）：
     *   response_type=code, client_id, redirect_uri, scope, state,
     *   code_challenge, code_challenge_method=S256
     *
     * 即使走 directToken 模式也照样带上 code_challenge：
     * 中转页会忽略它，但标准 token 端点需要；两边共用同一个 URL 生成逻辑，
     * 用户切换模式时不用改任何东西。
     *
     * 暂存内容（[PendingAuth]）也在这时写入，TTL 10 分钟。
     * 每次调用都覆盖旧的暂存 —— 用户连点两次「登录」时，
     * 只有最后一次的 state 有效，浏览器里剩的那个旧页面回来会校验失败，
     * 这是符合预期的（避免两个页面的回调互相干扰）。
     */
    override suspend fun buildAuthorizeUrl(): String = withContext(Dispatchers.IO) {
        // 授权地址没配置时给出明确提示，而不是拼出一个打不开的 URL
        if (config.authorizeUrl.isBlank()) {
            val message = "未配置登录授权地址，请在 app_config.xml 里填写 dsh_authorize_url"
            _state.value = DshAuthState.Error(message)
            throw IllegalStateException(message)
        }

        val verifier = Pkce.generateVerifier()
        val challenge = Pkce.challenge(verifier)
        val state = Pkce.randomState()
        val issuedAt = System.currentTimeMillis()

        mutex.withLock {
            writeSecret(
                KEY_PENDING,
                buildJsonObject {
                    put("verifier", verifier)
                    put("state", state)
                    put("issuedAt", issuedAt)
                    put("redirectUri", config.redirectUri)
                }.toString(),
            )
            // 进入 LoggingIn 前先清掉旧错误，否则 AccountScreen 会同时显示
            // 「正在登录」和上一次的错误文案。
            _state.value = DshAuthState.LoggingIn
        }

        Logx.d(TAG, "buildAuthorizeUrl: state=${Logx.redact(state)} ttl=${PENDING_TTL_MS}ms")
        buildAuthorizeUrlInternal(state, challenge)
    }

    private fun buildAuthorizeUrlInternal(state: String, challenge: String): String {
        // 授权页可能已经带查询串（例如 GitHub Pages 后面跟 ?v=2），
        // 所以分隔符要动态判断，不能无脑拼 "?"。
        val separator = if (config.authorizeUrl.contains('?')) "&" else "?"

        val params = linkedMapOf(
            "response_type" to "code",
            "client_id" to config.clientId,
            "redirect_uri" to config.redirectUri,
            "scope" to config.scope,
            "state" to state,
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
        )

        val query = params.entries
            .filter { it.value.isNotBlank() }
            // URLEncoder 会把空格编成 '+'，在 query 里合法但容易被中转误解，
            // 统一换成 %20 更稳。
            .joinToString("&") { (k, v) -> "$k=${encode(v)}" }

        return config.authorizeUrl + separator + query
    }

    // ========================================================================
    // 处理回调（本文件最关键的部分）
    // ========================================================================

    /**
     * 处理深链回调。
     *
     * **校验顺序严格按契约第 11 节，不可调整**，每一步的理由写在行内注释里。
     * 核心原则：在任何一步校验通过之前，绝不拿回调里的参数去换 token。
     *
     * @return true = 这个 URL 属于本 App 且处理完毕；false = 不归我管（调用方忽略）
     */
    override suspend fun handleCallback(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        // ---------- 步骤 1：scheme 与 host 必须与 redirectUri 一致 ----------
        // 先做这一步，是为了让「不属于本 App 的深链」以 false 返回，
        // 而不是被当成登录失败去写 Error 状态（否则别的功能被深链拉起时
        // 会在账号页闪一个「登录失败」，非常莫名其妙）。
        val expected = runCatching { Uri.parse(config.redirectUri) }.getOrNull()
            ?: return@withContext false

        val schemeMatches = uri.scheme.equals(expected.scheme, ignoreCase = true)
        val hostMatches = uri.host.equals(expected.host, ignoreCase = true)
        if (!schemeMatches || !hostMatches) {
            Logx.d(TAG, "handleCallback: 非本 App 回调，忽略")
            return@withContext false
        }

        // ---------- 步骤 2：取 state 并与暂存值做常量时间比较 ----------
        // ⚠️ 这是整个登录流程唯一可信的身份验证点。
        //    自定义 scheme 谁都能注册，所以「URL 能拉起 App」不等于「这是我发起的登录」。
        //    攻击者不知道我们刚随机生成的 state，因此伪造的回调会在这里被挡下。
        //    比较用 Pkce.constantTimeEquals：普通 == 会比较到第一个不同字符就返回，
        //    攻击者能靠测量响应时间逐位猜出 state。
        val pending = readPending() ?: return@withContext handleMissingPending()
        val returnedState = uri.getQueryParameter("state")

        if (!Pkce.constantTimeEquals(returnedState, pending.state)) {
            // 注意：这里**不换 token**。校验失败还去换码，等于帮攻击者完成一次交换。
            _state.value = DshAuthState.Error("回调校验失败（state 不匹配）")
            Logx.w(TAG, "handleCallback: state 不匹配，拒绝处理", null)
            // 仍然返回 true：这确实是发给我们的回调，只是校验没过，
            // 我们已经把它处理成 Error 状态了。返回 false 会让上层以为「没我的事」。
            return@withContext true
        }

        // ---------- 步骤 3：暂存是否过期（TTL 10 分钟） ----------
        val age = System.currentTimeMillis() - pending.issuedAt
        if (age > PENDING_TTL_MS || age < 0) {
            // age < 0 说明系统时间被往回调过，同样按过期处理（宁可让用户重登一次）
            clearPending()
            _state.value = DshAuthState.Error("登录已超时，请重试")
            Logx.w(TAG, "handleCallback: 暂存已过期 age=${age}ms", null)
            return@withContext true
        }

        // ---------- 步骤 4：error 参数 ----------
        // 用户主动取消是正常路径，不是错误：回 LoggedOut 而不是 Error，
        // 否则用户点了「取消」却看到红字报错。
        val error = uri.getQueryParameter("error")
        if (!error.isNullOrBlank()) {
            clearPending()
            if (error.equals("access_denied", ignoreCase = true)) {
                _state.value = DshAuthState.LoggedOut
                Logx.d(TAG, "handleCallback: 用户取消授权")
            } else {
                val desc = uri.getQueryParameter("error_description")
                _state.value = DshAuthState.Error(desc?.takeIf { it.isNotBlank() } ?: error)
                Logx.w(TAG, "handleCallback: 授权失败 error=$error", null)
            }
            return@withContext true
        }

        // ---------- 步骤 5：拿 token ----------
        _state.value = DshAuthState.LoggingIn

        val tokenResult: TokenResult = if (config.directTokenCallback) {
            // 5a. 直发模式：token 就在回调 URL 里，不需要任何网络请求。
            //     校验已经全过，此时才信任这个值。
            val directToken = uri.getQueryParameter("access_token")
            if (directToken.isNullOrBlank()) {
                clearPending()
                _state.value = DshAuthState.Error("授权回调里没有 access_token")
                return@withContext true
            }
            TokenResult(
                accessToken = directToken,
                refreshToken = uri.getQueryParameter("refresh_token"),
                expiresInSeconds = uri.getQueryParameter("expires_in")?.toLongOrNull(),
            )
        } else {
            // 5b. 标准模式：用 code + verifier 去 tokenUrl 换。
            val code = uri.getQueryParameter("code")
            if (code.isNullOrBlank()) {
                clearPending()
                _state.value = DshAuthState.Error("授权回调里没有 code")
                return@withContext true
            }
            if (config.tokenUrl.isBlank()) {
                clearPending()
                _state.value = DshAuthState.Error("未配置 token 端点（dsh_token_url），无法完成登录")
                return@withContext true
            }
            val exchanged = exchangeCodeForToken(code, pending.verifier)
            if (exchanged == null) {
                // 换码失败时**不**清 pending：用户可能只是网络抖动，
                // 保留暂存能让他在 10 分钟内重试同一次授权。
                _state.value = DshAuthState.Error("换取访问令牌失败，请重试")
                return@withContext true
            }
            exchanged
        }

        // ---------- 步骤 6：解析账号 → 加密落盘 → LoggedIn ----------
        // 账号信息优先从 URL 参数取（中转页方案会带 account/name/email），
        // 其次从 token 响应体取（标准 OIDC 会返回 id_token 里的资料）。
        val account = parseAccount(uri, tokenResult.rawJson)

        val expiresAt = tokenResult.expiresInSeconds
            ?.takeIf { it > 0 }
            ?.let { System.currentTimeMillis() + it * 1000L }

        mutex.withLock {
            writeSecret(KEY_ACCESS_TOKEN, tokenResult.accessToken)
            // 空字符串表示「没有」——写成 null 会走到删除分支，语义正确
            writeSecret(KEY_REFRESH_TOKEN, tokenResult.refreshToken?.takeIf { it.isNotBlank() })
            writeSecret(KEY_ACCOUNT, account.toJson())
            writeSecret(KEY_EXPIRES_AT, expiresAt?.toString())
            // 暂存参数用完即焚：防重放。同一份回调再送一次会因 pending 缺失而失败。
            clearPendingLocked()

            _state.value = DshAuthState.LoggedIn(account = account, expiresAt = expiresAt)
        }

        Logx.d(TAG, "handleCallback: 登录成功 account=${account.displayName}")
        scheduleRefresh()
        true
    }

    /**
     * 暂存缺失时的处理。
     *
     * 这是**重放攻击**的典型形态：攻击者拿到了之前那条回调 URL，
     * 或者用户在另一个设备上重试。没有暂存就无法验证 state，必须拒绝。
     */
    private suspend fun handleMissingPending(): Boolean {
        _state.value = DshAuthState.Error("登录会话已失效，请重新登录")
        Logx.w(TAG, "handleCallback: 找不到暂存参数（可能已用过或已过期）", null)
        return true
    }

    // ========================================================================
    // 令牌续期
    // ========================================================================

    /**
     * 取一个可用令牌。
     *
     * 三种情况：
     * 1. 没有令牌 → null（并保证状态是 LoggedOut）；
     * 2. 未过期（留 60 秒余量）→ 直接返回；
     * 3. 已过期 → 尝试 refresh_token；失败则登出并返回 null。
     *
     * 为什么留 60 秒余量：令牌可能在「检查时有效、请求到服务端时已过期」，
     * 余量能吃掉网络往返与时钟漂移。
     *
     * 无过期时间（expiresAt == null）时**直接当作长期有效**：
     * 中转页方案把 API Key 当 token 用，本来就不会过期，
     * 每次都去刷新只会制造无意义的失败。
     */
    override suspend fun freshAccessToken(): String? = withContext(Dispatchers.IO) {
        val expiresAt = readSecret(KEY_EXPIRES_AT)?.toLongOrNull()

        if (!isExpired(expiresAt)) {
            return@withContext readSecret(KEY_ACCESS_TOKEN)?.takeIf { it.isNotBlank() }
        }

        // 过期了：先试 refresh
        val refreshed = tryRefresh() ?: run {
            // 刷新失败：清干净，让用户重新登录（保留一个可读的提示）
            Logx.w(TAG, "freshAccessToken: 令牌过期且无法续期，转未登录", null)
            logout()
            null
        }

        refreshed
    }

    /**
     * 用 refresh_token 换新令牌。
     *
     * 不支持 refresh_token（直发模式）或没配 tokenUrl 时直接返回 null。
     * 任何网络异常都吞掉并返回 null —— 续期失败是可预期路径，不该抛给 UI。
     */
    private suspend fun tryRefresh(): String? = withContext(Dispatchers.IO) {
        if (config.directTokenCallback || config.tokenUrl.isBlank()) return@withContext null

        val refreshToken = readSecret(KEY_REFRESH_TOKEN)?.takeIf { it.isNotBlank() }
            ?: return@withContext null

        val body = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .add("client_id", config.clientId)
            .build()

        val request = Request.Builder()
            .url(config.tokenUrl)
            .post(body)
            .header("Accept", "application/json")
            .build()

        val result = runCatching {
            http.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) null
                else parseTokenJson(resp.body?.string().orEmpty())
            }
        }.onFailure {
            Logx.w(TAG, "tryRefresh 网络异常", it)
        }.getOrNull() ?: return@withContext null

        // 落盘新令牌。refresh_token 有可能轮换，返回了就更新。
        mutex.withLock {
            writeSecret(KEY_ACCESS_TOKEN, result.accessToken)
            result.refreshToken?.takeIf { it.isNotBlank() }?.let {
                writeSecret(KEY_REFRESH_TOKEN, it)
            }
            val expiresAt = result.expiresInSeconds
                ?.takeIf { it > 0 }
                ?.let { System.currentTimeMillis() + it * 1000L }
            writeSecret(KEY_EXPIRES_AT, expiresAt?.toString())
        }
        Logx.d(TAG, "tryRefresh: 续期成功")
        scheduleRefresh()
        result.accessToken
    }

    /**
     * 安排续期定时器。
     *
     * 策略：在过期前 2 分钟触发一次静默续期。
     * 没有过期时间（长期令牌）或没有 refresh_token 时不排 —— 排了也做不了事，
     * 只是白耗电量。
     *
     * 每次调用都先 cancel 旧 job：用户在设置页反复进出账号页时，
     * 不取消就会叠加出多个定时器，最终同时发起多次续期请求。
     */
    private fun scheduleRefresh() {
        refreshJob?.cancel()

        val current = _state.value
        if (current !is DshAuthState.LoggedIn) return
        val expiresAt = current.expiresAt ?: return

        val delayMs = expiresAt - System.currentTimeMillis() - REFRESH_AHEAD_MS
        // 已经进入「快过期」窗口，或压根不支持续期 → 不必排定时器
        if (delayMs <= 0) return

        refreshJob = scope.launch {
            delay(delayMs)
            runCatching { freshAccessToken() }
                .onFailure { Logx.w(TAG, "定时续期异常", it) }
        }
        Logx.d(TAG, "scheduleRefresh: ${delayMs}ms 后尝试续期")
    }

    /** 是否已过期（留 [EXPIRY_MARGIN_MS] 余量）；null 视为长期有效 */
    private fun isExpired(expiresAt: Long?): Boolean {
        if (expiresAt == null) return false
        return System.currentTimeMillis() >= expiresAt - EXPIRY_MARGIN_MS
    }

    // ========================================================================
    // 换码与解析
    // ========================================================================

    /**
     * 授权码换令牌（标准 OAuth2 授权码 + PKCE，RFC 6749 §4.1.3 / RFC 7636 §4.5）。
     *
     * 请求体必须是 `application/x-www-form-urlencoded`（不是 JSON），
     * 这是 RFC 明确定义的；用 JSON 会导致多数服务端直接 400。
     *
     * `code_verifier` 必须原样回传发起时生成的那一个 —— 所以它被加密暂存了。
     */
    private suspend fun exchangeCodeForToken(code: String, verifier: String): TokenResult? =
        withContext(Dispatchers.IO) {
            val body = FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("code", code)
                .add("redirect_uri", config.redirectUri)
                .add("client_id", config.clientId)
                .add("code_verifier", verifier)
                .build()

            val request = Request.Builder()
                .url(config.tokenUrl)
                .post(body)
                .header("Accept", "application/json")
                .build()

            runCatching {
                http.newCall(request).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        // 只记录状态码，不记录响应体（可能回显 code / verifier）
                        Logx.w(TAG, "换码失败 HTTP ${resp.code}", null)
                        return@withContext null
                    }
                    parseTokenJson(text)
                }
            }.onFailure {
                // IOException 或解析异常都当作失败；不把异常抛给 handleCallback
                Logx.w(TAG, "换码异常", it)
            }.getOrNull()
        }

    /**
     * 解析 token 端点响应。
     *
     * 标准响应：`{"access_token":"...","token_type":"Bearer","expires_in":3600,
     *           "refresh_token":"...","scope":"..."}`
     * 部分实现把用户资料嵌在同一个 JSON 里（`{"user":{"name":...}}`），
     * 由 [parseAccount] 另行处理。
     */
    private fun parseTokenJson(raw: String): TokenResult? {
        val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: return null

        val accessToken = obj.str("access_token") ?: return null

        return TokenResult(
            accessToken = accessToken,
            refreshToken = obj.str("refresh_token"),
            expiresInSeconds = obj.str("expires_in")?.toLongOrNull(),
            rawJson = raw,
        )
    }

    /**
     * 解析账号信息。
     *
     * 优先级：
     * 1. 回调 URL 参数 `account` / `name` / `email` / `id`
     *    （中转页方案：它把用户填的信息直接放到 query 里）
     * 2. token 响应 JSON 里的 `user` / `account` 子对象
     * 3. token 响应 JSON 的顶层同名字段
     *
     * 都取不到时返回**空 DshAccount**（而不是 null）：
     * 登录本身是成功的，只是没有资料可展示 —— displayName 会兜底成「已登录 DSH」。
     *
     * ⚠️ 安全注意：只有前五步校验全部通过、并且**确实拿到了 token** 之后，
     *    这里才会被调用。这保证伪造的 account 参数无法单独造成「显示已登录」。
     */
    private fun parseAccount(uri: Uri, rawJson: String?): DshAccount {
        val fromUrl = DshAccount(
            id = uri.getQueryParameter("account_id") ?: uri.getQueryParameter("user_id"),
            name = uri.getQueryParameter("account") ?: uri.getQueryParameter("name"),
            email = uri.getQueryParameter("email"),
        )
        if (!fromUrl.name.isNullOrBlank() || !fromUrl.email.isNullOrBlank()) return fromUrl

        // 从 token 响应里捞
        val obj = rawJson?.let {
            runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull()
        }
        if (obj != null) {
            // 先找嵌套的 user / account 对象
            val nested = (obj["user"] as? JsonObject) ?: (obj["account"] as? JsonObject)
            if (nested != null) {
                val acc = DshAccount(
                    id = nested.str("id") ?: nested.str("sub") ?: nested.str("user_id"),
                    name = nested.str("name") ?: nested.str("display_name")
                        ?: nested.str("preferred_username"),
                    email = nested.str("email"),
                )
                if (!acc.name.isNullOrBlank() || !acc.email.isNullOrBlank() || !acc.id.isNullOrBlank()) {
                    return acc
                }
            }

            // 再试顶层同名字段
            val top = DshAccount(
                id = obj.str("user_id") ?: obj.str("sub"),
                name = obj.str("name") ?: obj.str("display_name"),
                email = obj.str("email"),
            )
            if (!top.name.isNullOrBlank() || !top.email.isNullOrBlank() || !top.id.isNullOrBlank()) {
                return top
            }
        }

        // 兜底：URL 上可能只带了 id
        return fromUrl
    }

    // ========================================================================
    // 暂存参数
    // ========================================================================

    /**
     * 暂存的一次登录参数。
     *
     * 之所以三个字段要一起原子写（打包成一个 JSON 存进一个 secret key），
     * 是因为分开存会有中间态：写到 verifier 但还没写 state 时进程被杀，
     * 下次读出来的就是一个残缺的暂存，校验行为不可预测。
     */
    private data class PendingAuth(
        val verifier: String,
        val state: String,
        val issuedAt: Long,
        val redirectUri: String?,
    )

    private suspend fun readPending(): PendingAuth? {
        // 必须走加密存储，不能用内存兜底：
        // 用户从浏览器回来时，系统很可能已经把 App 进程回收重建过，
        // 这时内存里什么都没有；只认内存会导致每次冷启动回来都「会话已失效」。
        // 这也是把暂存参数加密落盘的**唯一理由**，值得多花一次 AES-GCM。
        val raw = readSecret(KEY_PENDING) ?: return null
        val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: return null

        val verifier = obj.str("verifier") ?: return null
        val state = obj.str("state") ?: return null
        val issuedAt = obj.str("issuedAt")?.toLongOrNull() ?: return null

        return PendingAuth(
            verifier = verifier,
            state = state,
            issuedAt = issuedAt,
            redirectUri = obj.str("redirectUri"),
        )
    }

    private suspend fun clearPending() {
        mutex.withLock { clearPendingLocked() }
    }

    /** 调用方必须已持锁 */
    private suspend fun clearPendingLocked() {
        writeSecret(KEY_PENDING, null)
    }

    // ========================================================================
    // 密文存取（含内存兜底）
    // ========================================================================

    private suspend fun readSecret(key: String): String? {
        val store = secretStore
        if (store != null) {
            return runCatching { store.readSecret(key) }
                .onFailure { Logx.w(TAG, "读取密文失败 key=$key", it) }
                .getOrNull()
        }

        // 内存兜底：正常情况下存的是密文（带 [MEMORY_CIPHER_MARK] 前缀），
        // 只有 Keystore 不可用时才会退化成明文 —— 而那也**只在内存里**，
        // 进程一退出就没了，绝不会写盘。
        val mem = memoryFallback[key] ?: return null
        return if (mem.startsWith(MEMORY_CIPHER_MARK)) {
            secretBox.decrypt(mem.removePrefix(MEMORY_CIPHER_MARK))
        } else {
            mem
        }
    }

    private suspend fun writeSecret(key: String, plain: String?) {
        if (plain.isNullOrEmpty()) {
            memoryFallback.remove(key)
        } else {
            // 即便只是内存兜底，也尽量存密文：万一有人 dump 进程内存，
            // 拿到的也不是明文令牌。
            memoryFallback[key] = runCatching { MEMORY_CIPHER_MARK + secretBox.encrypt(plain) }
                .getOrElse { plain }
        }

        val store = secretStore ?: return
        runCatching { store.writeSecret(key, plain) }
            .onFailure { Logx.w(TAG, "写入密文失败 key=$key", it) }
    }

    // ========================================================================
    // 常量
    // ========================================================================

    private companion object {
        const val TAG = "DshAuth"

        /** 暂存参数的有效期：10 分钟（契约第 11 节） */
        const val PENDING_TTL_MS = 10 * 60 * 1000L

        /** 过期判定余量：提前 60 秒认为已过期，吃掉网络往返 */
        const val EXPIRY_MARGIN_MS = 60 * 1000L

        /** 定时续期提前量：过期前 2 分钟 */
        const val REFRESH_AHEAD_MS = 2 * 60 * 1000L

        /** 内存兜底里「这是密文」的标记前缀 */
        const val MEMORY_CIPHER_MARK = "enc:"

        // ---- 密文键名。改名等于所有人掉登录，别动。 ----
        const val KEY_ACCESS_TOKEN = "dsh_access_token"
        const val KEY_REFRESH_TOKEN = "dsh_refresh_token"
        const val KEY_ACCOUNT = "dsh_account"
        const val KEY_EXPIRES_AT = "dsh_expires_at"
        const val KEY_PENDING = "dsh_pending_auth"
    }

    /** 换到/续到的令牌 */
    private data class TokenResult(
        val accessToken: String,
        val refreshToken: String? = null,
        val expiresInSeconds: Long? = null,
        val rawJson: String? = null,
    )
}

// ============================================================================
// 小工具
// ============================================================================

/** 查询参数编码：空格用 %20 而不是 '+'，避免中转把加号当字面量 */
private fun encode(value: String): String =
    URLEncoder.encode(value, "UTF-8").replace("+", "%20")

/** 取 JsonObject 的字符串字段；类型不符/缺失返回 null */
private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
