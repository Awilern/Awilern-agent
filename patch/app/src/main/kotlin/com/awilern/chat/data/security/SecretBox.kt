// ============================================================================
// SecretBox.kt —— 凭据落盘的唯一加密入口
// ============================================================================
// 这个文件干什么：
//   把 API Key / 登录令牌这类明文，用 AndroidKeyStore 里的硬件级密钥加密成
//   一个可安全写进磁盘的字符串；解密失败时安静地返回 null。
//
// 为什么这样设计：
//   1. 密钥**存在 AndroidKeyStore，不进 App 代码也不进文件**。攻破 App 目录、
//      甚至备份出整个 files/ 也拿不到密钥，因此拿到的密文无法解回明文。
//   2. 算法选 AES/GCM/NoPadding：
//      - AES-256 提供机密性；
//      - GCM 是 AEAD，自带完整性校验 —— 密文被改一个字节，解密就会抛异常
//        （若用 CBC，攻击者篡改密文可以造成「可预测的明文变形」，这是真实攻击面）。
//   3. `setRandomizedEncryptionRequired(true)`：强制每次加密都由系统生成新的随机 IV。
//      这杜绝了 GCM 最致命的误用 —— **同一密钥 + 同一 IV 加密两次会泄漏明文异或值**，
//      而且会直接破坏完整性校验。代价是：IV 必须从 `cipher.iv` 现场取出来，
//      随密文一起存（IV 本身不是秘密，可以明文存）。
//   4. 密文格式 `v1|<base64(iv)>|<base64(ciphertext)>`：
//      带版本号是为了将来换算法（v2 = 例如 Chacha20 或换密钥别名）时，
//      能识别老数据并做迁移，而不是让用户的所有 Key 一夜失效。
//   5. [decrypt] 契约规定**绝不抛异常**：密钥被系统失效（用户改了锁屏密码、
//      恢复出厂、指纹重录都可能触发）、数据被篡改、格式不对——一律返回 null，
//      让上层走「请重新设置 API Key」的正常流程。抛异常会让 App 在启动时崩。
//
// 安全考量：
//   - 本文件是**整个工程里唯一**允许 import android.security.keystore.* 的地方
//     （契约硬性要求，便于安全审计时一眼定位）。
//   - 绝不打印任何明文、密文、IV；只打印「加密/解密失败了」这件事本身。
//   - `setUserAuthenticationRequired(false)`：聊天 App 每次发请求都要用 Key，
//     若要求每次用户认证，后台流式请求会被打断。这是有意的可用性取舍：
//     威胁模型是「拿到手机的人」而非「拿到磁盘文件的人」。
//   - `setInvalidatedByBiometricEnrollment(false)`：避免用户加/删指纹导致 Key 失效。
//   - Keystore 不可用（极少数廉价机 / 系统异常）时，[AndroidSecretBox.encrypt]
//     抛 SecretBoxException，由 UI 提示「无法安全保存密钥」，**绝不**降级成
//     明文存储 —— 静默降级是这类实现最常见的安全事故。
// ============================================================================

package com.awilern.chat.data.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.awilern.chat.Logx
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 加密失败的统一异常。上层应提示用户「无法安全保存」并禁用保存按钮。 */
class SecretBoxException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 凭据加密接口。
 *
 * 抽成接口的理由：SecretBox 依赖 AndroidKeyStore，在 JVM 单测里跑不了；
 * 上层（SettingsStore / DshAuthManager）只依赖这个接口，
 * 测试时塞一个假的纯 JVM 实现即可。
 */
interface SecretBox {

    /**
     * 加密。
     * @return `"v1|<base64(iv)>|<base64(ciphertext)>"`
     * @throws SecretBoxException 加密失败（Keystore 不可用等）
     */
    fun encrypt(plain: String): String

    /**
     * 解密。
     * @return 明文；cipher 为 null/空、格式不对、密钥失效、完整性校验失败时返回 **null**
     */
    fun decrypt(cipher: String?): String?
}

/**
 * AndroidKeyStore 实现。
 *
 * @param context 只用 application context（本类不持有 Activity）。
 */
class AndroidSecretBox(context: Context) : SecretBox {

    // 只保留 applicationContext，防止意外持有 Activity 造成泄漏
    private val appContext: Context = context.applicationContext

    override fun encrypt(plain: String): String {
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            // ENCRYPT_MODE 且密钥开启 randomizedEncryptionRequired 时，
            // 不能在 init 时传 IV —— 必须不传，让系统自己生成。
            cipher.init(Cipher.ENCRYPT_MODE, obtainKey())

            val cipherText = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            // IV 必须现场从 cipher 取；硬编码 IV 会立刻破坏 GCM 安全性。
            val iv = cipher.iv
                ?: throw SecretBoxException("加密后没有拿到 IV（randomizedEncryptionRequired 未生效）")

            buildString {
                append(VERSION_V1)
                append('|')
                // 用自带的 Base64Codec 而不是 java.util.Base64：
                // 后者要 API 26，本工程 minSdk 24，在 Android 7.x 上会崩。
                append(Base64Codec.encodeStandard(iv))
                append('|')
                append(Base64Codec.encodeStandard(cipherText))
            }
        } catch (e: SecretBoxException) {
            Logx.w(TAG, "加密失败", e)
            throw e
        } catch (t: Throwable) {
            // 包装成统一异常：调用方只处理一种异常类型
            Logx.w(TAG, "加密失败（Keystore 异常）", t)
            throw SecretBoxException("无法加密保存（设备密钥库不可用）", t)
        }
    }

    override fun decrypt(cipher: String?): String? {
        // 契约：绝不抛异常。这里整个包在 runCatching 里。
        if (cipher.isNullOrBlank()) return null

        return runCatching {
            val parts = cipher.split('|')
            // 严格三段校验：段数不对说明数据被污染，直接失败
            if (parts.size != 3) {
                Logx.w(TAG, "密文格式不对（段数=${parts.size}）", null)
                return null
            }

            val version = parts[0]
            if (version != VERSION_V1) {
                // 将来 v2 在这里加分支做迁移；当前只认 v1
                Logx.w(TAG, "未知密文版本：$version", null)
                return null
            }

            val iv = Base64Codec.decode(parts[1])
            val payload = Base64Codec.decode(parts[2])

            val cipherText = Cipher.getInstance(TRANSFORMATION)
            // GCM 的 tag 长度固定 128 bit（16 字节），这是唯一正确的取值
            cipherText.init(Cipher.DECRYPT_MODE, obtainKey(), GCMParameterSpec(GCM_TAG_BITS, iv))

            String(cipherText.doFinal(payload), Charsets.UTF_8)
        }.onFailure {
            // 常见原因：密钥被系统失效（改锁屏/恢复出厂）、密文被篡改（AEAD 校验失败）
            Logx.w(TAG, "解密失败，按未设置处理", it)
        }.getOrNull()
    }

    // ========================================================================
    // 密钥获取
    // ========================================================================

    /**
     * 取得（必要时创建）别名固定为 [KEY_ALIAS] 的 AES-256 密钥。
     *
     * 这段用了 `synchronized` 而不是只靠 Keystore 的线程安全：
     * 「先判断存在、再生成」是典型的 check-then-act，两个线程同时首次加密
     * 可能都判定不存在，其中一个的 generateKey 会抛
     * "Key with alias already exists" 之类的异常。加锁后彻底避免。
     */
    @Synchronized
    private fun obtainKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { entry ->
            return entry.secretKey
        }

        // 不存在则创建。参数说明见文件头。
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE_BITS)
                // 每次加密强制随机 IV —— 因此 IV 必须从 cipher.iv 取，见 encrypt()
                .setRandomizedEncryptionRequired(true)
                // 聊天要在后台发请求，不能要求每次用户认证
                .setUserAuthenticationRequired(false)
                // 加/删生物识别不让密钥失效（minSdk 24，该 API 需 24+，故安全）
                .setInvalidatedByBiometricEnrollment(false)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val TAG = "SecretBox"

        /** Keystore 提供者名 */
        const val ANDROID_KEYSTORE = "AndroidKeyStore"

        /** 密钥别名。改名等同于「所有已保存凭据失效」，非必要不要动。 */
        const val KEY_ALIAS = "awilern_secret_v1"

        /** AES-256（契约要求 256 位；minSdk 24 已全面支持） */
        const val KEY_SIZE_BITS = 256

        /** AES/GCM/NoPadding —— AEAD，带完整性校验 */
        const val TRANSFORMATION = "AES/GCM/NoPadding"

        /** GCM 认证标签长度（bit）：128 是推荐值 */
        const val GCM_TAG_BITS = 128

        /** 密文格式版本标记 */
        const val VERSION_V1 = "v1"
    }
}
