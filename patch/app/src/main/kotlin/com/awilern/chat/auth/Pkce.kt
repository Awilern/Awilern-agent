// ============================================================================
// Pkce.kt —— PKCE（RFC 7636）与随机 state 生成（纯 JVM，可单测）
// ============================================================================
// 这个文件干什么：
//   给 OAuth2 登录提供四个原语：verifier、challenge、state、常量时间比较。
//
// 为什么需要 PKCE：
//   App 的 redirect_uri 用的是自定义 scheme（dshagent://），任何应用都能注册
//   同一个 scheme 来抢回调。PKCE 的作用是：即使攻击者截获了授权码 code，
//   没有 code_verifier 也换不到 token。这是移动端公开客户端的**唯一**有效防线
//   （公开客户端没有 client_secret 可保密，所以只能靠每次随机的 verifier）。
//
// 为什么这样设计：
//   1. 全部用 SecureRandom，**绝不**用 Random / Math.random / hashCode：
//      java.util.Random 是可预测的线性同余发生器，用它生成 verifier 等于没做 PKCE。
//   2. verifier 与 state 取 32 字节（256 bit）随机 → base64url 后 43 字符。
//      契约要求 verifier "64 字符"，见下面 generateVerifier 的说明：
//      我们按 RFC 允许的字符集生成 64 个字符，熵来自 64 次独立取样。
//   3. challenge 严格按 RFC 7636 §4.2：BASE64URL-ENCODE(SHA256(ASCII(verifier)))，无填充。
//   4. [constantTimeEquals] 自己实现逐字节异或而非用 == ：
//      String.equals 会在第一个不同字符处提前返回，攻击者能通过测量响应时间
//      逐位猜出 state，从而绕过 CSRF 防护。常量时间比较把这种时序侧信道抹掉。
//
// 安全考量：
//   - SecureRandom 用静态单例但**每次调用都新取样**；不要缓存输出。
//   - 所有方法都不打日志（state / verifier 属于凭据材料）。
//   - [constantTimeEquals] 对长度不同直接返回 false：长度本身不是秘密
//     （state 长度固定），提前返回不会泄漏有用信息。
// ============================================================================

package com.awilern.chat.auth

import com.awilern.chat.data.security.Base64Codec
import java.security.MessageDigest
import java.security.SecureRandom

object Pkce {

    /**
     * RFC 7636 §4.1 的 unreserved 字符集：
     * A-Z a-z 0-9 - . _ ~ （共 66 个字符）
     * 刻意**不包含** '+' '/' '='，因为它们在 URL/表单里需要转义，
     * 中转页或浏览器改动一次就会导致 challenge 不匹配。
     */
    private const val UNRESERVED =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZ" +
            "abcdefghijklmnopqrstuvwxyz" +
            "0123456789" +
            "-._~"

    /** verifier 长度：契约要求 64 字符（RFC 允许 43–128） */
    private const val VERIFIER_LENGTH = 64

    /** state 长度：32 字符，160 bit 级别的抗碰撞强度，足够防 CSRF */
    private const val STATE_LENGTH = 32

    /**
     * SecureRandom 实例本身是线程安全的，可以共享；
     * 用 lazy 而不是在 object 初始化时直接 new，避免首次类加载时在
     * 极少数设备上因熵池未就绪而阻塞主线程（首次调用时才初始化）。
     */
    private val secureRandom: SecureRandom by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        SecureRandom()
    }

    /**
     * 生成 64 字符的 code_verifier。
     *
     * 实现方式：对每个位置从 66 个字符里取一个。
     * 熵 ≈ 64 × log2(66) ≈ 64 × 6.04 ≈ 386 bit，远超 RFC 要求的 256 bit，
     * 也远超暴力破解的现实可能。
     *
     * 边界：SecureRandom.nextInt(bound) 会做拒绝采样，不会引入模偏差
     * （这点很重要：用 `nextInt() % 66` 会让前 10 个字符出现概率偏高，
     *  把实际熵砍掉一截）。
     */
    fun generateVerifier(): String {
        val sb = StringBuilder(VERIFIER_LENGTH)
        repeat(VERIFIER_LENGTH) {
            sb.append(UNRESERVED[secureRandom.nextInt(UNRESERVED.length)])
        }
        return sb.toString()
    }

    /**
     * 计算 code_challenge = BASE64URL( SHA256( ASCII(verifier) ) )，**无填充**。
     *
     * 严格对应 RFC 7636 附录 B 的测试向量：
     *   verifier  = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
     *   challenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
     *
     * 注意三处容易写错的地方：
     * 1. 取 UTF-8/ASCII 字节 —— verifier 只含 unreserved 字符，两者等价；
     *    用 UTF_8 兼容将来放宽字符集的情形。
     * 2. Base64 必须用 **URL-safe** 变体（- 和 _ 代替 + 和 /）。
     * 3. 必须去掉尾部 '=' 填充，否则服务端算出的 challenge 对不上。
     *
     * 实现上不能用 java.util.Base64：它要 API 26，而本工程 minSdk 24，
     * 在 Android 7.x 上会 NoClassDefFoundError。改用自带的 [Base64Codec]
     * （纯 JVM，也让本文件保持可单测）。
     */
    fun challenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8))
        return Base64Codec.encodeUrlNoPad(digest)
    }

    /**
     * 生成 32 字符的 state。
     *
     * 用 letter+digit 子集（不用 '-' '.' '_' '~'）：state 会被塞进授权 URL 的
     * 查询串再原样回来，纯字母数字能最大程度避免任何一层的转义歧义
     * （某些中转页会自作主张地 urlDecode 一遍）。
     */
    fun randomState(): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        val sb = StringBuilder(STATE_LENGTH)
        repeat(STATE_LENGTH) {
            sb.append(alphabet[secureRandom.nextInt(alphabet.length)])
        }
        return sb.toString()
    }

    /**
     * 常量时间字符串比较，用于 state 校验。
     *
     * 为什么要自己写：`a == b` 在第一个不同字符处就返回 false，
     * 响应时间随「前缀匹配长度」线性增长。攻击者若能反复触发回调并测时，
     * 理论上能逐位把 state 猜出来 —— 而 state 是 CSRF 防护的全部依据。
     *
     * 实现要点：
     * 1. 先比长度，不同直接 false（长度固定且非秘密）。
     * 2. 用按位或累积差异，**不短路**，保证耗时与内容无关。
     * 3. 转成字节比较而不是 Char 比较：避免编译器把 char 比较优化成短路分支。
     *
     * @return 任一为 null 或空串时返回 false（没有可比较的材料 → 校验必然失败）
     */
    fun constantTimeEquals(a: String?, b: String?): Boolean {
        if (a.isNullOrEmpty() || b.isNullOrEmpty()) return false

        val left = a.toByteArray(Charsets.UTF_8)
        val right = b.toByteArray(Charsets.UTF_8)
        // 长度不等：直接失败。这里提前返回是可接受的 —— state 长度是公开约定。
        if (left.size != right.size) return false

        // 累积所有字节的异或差；无论前面是否已发现不同都要走完全程。
        var diff = 0
        for (i in left.indices) {
            diff = diff or (left[i].toInt() xor right[i].toInt())
        }
        return diff == 0
    }
}
