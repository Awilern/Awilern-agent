// ============================================================================
// SettingsStore.kt —— 应用设置与 API Key 的持久化
// ============================================================================
// 这个文件干什么：
//   存「接口地址 / 模型名 / 三个超时 / 水印开关 / system 字数上限」这些设置，
//   以及用户填的 API Key（加密后存）。
//
// 为什么用 DataStore 而不是 SharedPreferences：
//   1. DataStore 是 Flow 优先的 API，设置改了 UI 自动重组，不用到处手动通知。
//   2. 它的写入是「异步 + 原子」的，不会像 SharedPreferences.apply() 那样
//      在极端情况下产生半写状态。
//   3. 它天然运行在 IO 线程，不需要调用方关心线程切换。
//
// 为什么这样设计：
//   1. 用单个 Preferences key 存整个 [AppSettings] 的 JSON：
//      设置字段会随版本增加，逐字段存取意味着每加一个字段要改三处
//      （读、写、默认值）。整体 JSON + `ignoreUnknownKeys` 让加字段零成本，
//      老版本写下的数据也能被新版本读出来。
//   2. `update(transform)` 用 Mutex 串行化「读-改-写」：
//      DataStore 的 edit 本身对单次事务是原子的，但「先读当前值、算新值、
//      再写」这一整段不是。设置页快速连点两个开关时，不加锁会丢其中一个。
//   3. API Key **单独一个 key，存密文**。明文只在内存里出现一瞬，
//      绝不 writeText 到磁盘。这是本文件最重要的安全约束。
//   4. `settings` / `apiKey` 都是 Flow：设置页改完立刻反映到聊天页，
//      不需要重启或手动 refresh。
//
// 安全考量：
//   - 解密失败（密钥失效）时 apiKey 流发 null，UI 显示「未设置」，
//     用户重新填一次即可恢复 —— 而不是让 App 崩在启动路上。
//   - 任何日志都不得打印 API Key；需要标识时用 Logx.redact。
//   - 单独暴露 [currentApiKey]：流式客户端每次请求都要读，但不想因此
//     让整个 Flow 链路被订阅一生。
// ============================================================================

package com.awilern.chat.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.awilern.chat.Logx
import com.awilern.chat.data.security.SecretBox
import com.awilern.chat.data.security.SecretBoxException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 应用设置。
 *
 * 全部字段都有默认值：这样「首次启动时 Preferences 里什么都没有」也能正常跑，
 * 不需要写一份种子数据。
 */
@Serializable
data class AppSettings(
    /** 完整根地址，含版本路径，如 https://api.openai.com/v1 */
    val baseUrl: String = "https://api.openai.com/v1",
    val model: String = "gpt-4o-mini",
    val connectTimeoutMs: Long = 30_000,
    /** 流式读取超时，默认 5 分钟 */
    val readTimeoutMs: Long = 300_000,
    /** 0 = 不限总时长（流式推荐值） */
    val totalTimeoutMs: Long = 0,
    val watermarkEnabled: Boolean = true,
    /** system 拼接后的字符上限，超出截断 */
    val systemPromptMaxChars: Int = 8000,
)

interface SettingsStore {
    val settings: Flow<AppSettings>

    /** 解密后的明文 API Key，未设置为 null */
    val apiKey: Flow<String?>

    suspend fun current(): AppSettings
    suspend fun currentApiKey(): String?

    /** 原子读改写；实现内部必须加锁 */
    suspend fun update(transform: (AppSettings) -> AppSettings)

    /** 传 null 或空串表示清除 */
    suspend fun saveApiKey(key: String?)
}

/**
 * 通用「加密小仓库」：给登录模块存令牌用。
 *
 * 为什么需要这个接口（而不是在 [SettingsStore] 上加几个 saveToken 方法）：
 *   1. 契约第 11 节把 `DefaultDshAuthManager` 的构造参数钉死成
 *      `(config, settings, secretBox, http, scope)` —— 没有 Context，也没有 File。
 *      它唯一能落盘的通道就是 [settings]，但 [SettingsStore] 是给聊天设置用的，
 *      塞进 access_token 之类的方法会污染那个接口的语义。
 *   2. 所以单独开一个**内部**接口：auth 层按需 `settings as? SecretStore` 取用。
 *      拿不到（例如单测里塞了个假的 SettingsStore）就退化成内存存储，
 *      功能可用、只是重启后需要重新登录 —— 绝不因此崩溃。
 *
 * 实现要求：**只存密文**。明文只在内存里出现，绝不 writeText 到磁盘。
 */
interface SecretStore {

    /** 读出并解密；未设置或解密失败返回 null */
    suspend fun readSecret(key: String): String?

    /** 加密后写入；传 null 或空串表示删除该键 */
    suspend fun writeSecret(key: String, plain: String?)
}

/**
 * DataStore 实现。
 *
 * @param context 只用 applicationContext
 * @param secretBox 负责 API Key 的加解密
 */
class DataStoreSettingsStore(
    context: Context,
    private val secretBox: SecretBox,
) : SettingsStore, SecretStore {

    private val appContext: Context = context.applicationContext

    /**
     * 进程内唯一的「读-改-写」锁。
     *
     * 用 Mutex 而不是 synchronized：update 是 suspend 函数，
     * 持锁期间会挂起（等 DataStore 的磁盘 IO），用阻塞锁会占住线程。
     */
    private val writeMutex = Mutex()

    private val json = Json {
        ignoreUnknownKeys = true  // 老版本数据多出字段时不崩
        encodeDefaults = true     // 显式写全字段，便于人肉查看
        prettyPrint = false
    }

    /**
     * 设置流。
     *
     * map 里的 runCatching 覆盖「JSON 损坏」和「类型不符」两种情况：
     * 坏数据不应该让整个 App 崩，退回默认设置即可。
     */
    override val settings: Flow<AppSettings> = appContext.dataStore.data.map { prefs ->
        decodeSettings(prefs[KEY_SETTINGS])
    }

    /**
     * API Key 流：**只解密，不解密失败就 null**。
     *
     * 注意这里不做 stateIn 缓存 —— 每次订阅解密一次的开销很小（一次 AES-GCM），
     * 而缓存意味着「用户改了 Key 但读到的还是旧值」，反而容易出诡异 bug。
     */
    override val apiKey: Flow<String?> = appContext.dataStore.data.map { prefs ->
        decryptKey(prefs[KEY_API_KEY])
    }

    override suspend fun current(): AppSettings =
        decodeSettings(appContext.dataStore.data.first()[KEY_SETTINGS])

    override suspend fun currentApiKey(): String? =
        decryptKey(appContext.dataStore.data.first()[KEY_API_KEY])

    /**
     * 原子读改写。
     *
     * 关键点：**在锁内重新读一次当前值**，而不是用外面传进来的旧值。
     * 否则两个并发 update 会互相覆盖（后写的把先写的改动抹掉）。
     */
    override suspend fun update(transform: (AppSettings) -> AppSettings) {
        writeMutex.withLock {
            appContext.dataStore.edit { prefs ->
                val old = decodeSettings(prefs[KEY_SETTINGS])
                val new = transform(old)
                prefs[KEY_SETTINGS] = json.encodeToString(AppSettings.serializer(), new)
            }
        }
    }

    /**
     * 保存 API Key。
     *
     * null / 空白 → 直接移除这个 key（连密文都不留）。
     * 加密失败 → 记日志并保留原值，让 UI 能提示「保存失败」，
     * **绝不**降级成明文写入。
     */
    override suspend fun saveApiKey(key: String?) {
        val trimmed = key?.trim()

        if (trimmed.isNullOrEmpty()) {
            writeMutex.withLock {
                appContext.dataStore.edit { prefs -> prefs.remove(KEY_API_KEY) }
            }
            Logx.d(TAG, "apiKey 已清除")
            return
        }

        // 加密在锁外做：AES-GCM 是纯 CPU 操作，不需要占住写锁。
        val encrypted = try {
            secretBox.encrypt(trimmed)
        } catch (e: SecretBoxException) {
            // 不写盘、不降级：把异常留给调用方决定如何提示用户。
            Logx.w(TAG, "apiKey 加密失败，未保存", e)
            throw e
        }

        writeMutex.withLock {
            appContext.dataStore.edit { prefs -> prefs[KEY_API_KEY] = encrypted }
        }
        // 只打印脱敏后的形态（前 4 位 + 长度），足以判断「是不是同一个 key」
        Logx.d(TAG, "apiKey 已保存：${Logx.redact(trimmed)}")
    }

    // ========================================================================
    // SecretStore 实现（给登录模块存令牌）
    // ========================================================================

    /**
     * 读密文并解密。
     *
     * 键名加 `secret_` 前缀，与聊天设置的两个键在同一个 Preferences 文件里
     * 但互不干扰；用 dynamic key 而不是固定 key，是为了让登录模块自己决定
     * 「要存几样东西」（access_token / refresh_token / account / expires_at）。
     */
    override suspend fun readSecret(key: String): String? {
        val cipher = appContext.dataStore.data.first()[stringPreferencesKey(SECRET_PREFIX + key)]
        if (cipher.isNullOrBlank()) return null
        return secretBox.decrypt(cipher)
    }

    override suspend fun writeSecret(key: String, plain: String?) {
        val prefKey = stringPreferencesKey(SECRET_PREFIX + key)
        val trimmed = plain?.trim()

        if (trimmed.isNullOrEmpty()) {
            writeMutex.withLock {
                appContext.dataStore.edit { prefs -> prefs.remove(prefKey) }
            }
            return
        }

        // 加密失败时直接抛出，由调用方决定如何提示；绝不降级成明文写盘。
        val encrypted = secretBox.encrypt(trimmed)
        writeMutex.withLock {
            appContext.dataStore.edit { prefs -> prefs[prefKey] = encrypted }
        }
    }

    // ========================================================================
    // 内部工具
    // ========================================================================

    /** JSON → AppSettings；缺失或损坏时返回全默认值 */
    private fun decodeSettings(raw: String?): AppSettings {
        if (raw.isNullOrBlank()) return AppSettings()
        return runCatching {
            json.decodeFromString(AppSettings.serializer(), raw)
        }.onFailure {
            Logx.w(TAG, "设置 JSON 解析失败，使用默认值", it)
        }.getOrDefault(AppSettings())
    }

    /** 密文 → 明文；未设置或解密失败都返回 null */
    private fun decryptKey(cipher: String?): String? {
        if (cipher.isNullOrBlank()) return null
        // SecretBox.decrypt 契约保证不抛异常，这里不必再包 try/catch
        return secretBox.decrypt(cipher)
    }

    companion object {
        private const val TAG = "Settings"

        private val KEY_SETTINGS = stringPreferencesKey("app_settings_json")

        /** API Key 的密文（v1|iv|ciphertext），明文永不下盘 */
        private val KEY_API_KEY = stringPreferencesKey("api_key_cipher")

        /**
         * 登录令牌等密钥的前缀。放在同一个 DataStore 里而不是另开一个文件：
         * 两个 DataStore 实例容易在启动竞态下互相干扰，一个文件最省心。
         */
        const val SECRET_PREFIX = "secret_"
    }
}

/**
 * DataStore 的单例委托。
 *
 * 放在文件级（而不是类里）的原因：DataStore 规范要求**同一个文件只能有一个
 * DataStore 实例**，否则多实例并发写会抛 IllegalStateException
 * （"There are multiple DataStores active for the same file"）。
 * 用属性委托 `by preferencesDataStore` 天然保证进程内只建一次。
 * 文件名必须与类里注释的 "awilern_settings" 一致；改名等于所有设置丢失。
 */
private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "awilern_settings",
)
