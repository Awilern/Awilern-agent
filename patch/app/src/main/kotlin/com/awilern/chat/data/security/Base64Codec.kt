// ============================================================================
// Base64Codec.kt —— 纯 Kotlin 的 Base64 编解码
// ============================================================================
// 这个文件干什么：
//   提供 Base64（标准字母表与 URL-safe 字母表）的编解码，供 PKCE 的
//   code_challenge 计算与 [AndroidSecretBox] 的密文格式使用。
//
// 为什么不用 java.util.Base64：
//   **java.util.Base64 是 API 26 才加入 Android 的**，而本工程 minSdk 是 24。
//   在 API 24/25 的设备上调用它会在运行时抛 NoClassDefFoundError ——
//   这是那种「开发机是 API 34，一上线到老手机就崩」的典型事故。
//   底座没有开启 core library desugaring，所以不能指望它被补齐。
//   自己写 60 行比改 minSdk 或加 desugaring 都更可控。
//
// 为什么不用 android.util.Base64：
//   PKCE（auth/Pkce.kt）必须保持「纯 JVM 可测、不 import android.*」，
//   一旦用 android.util.Base64 就只能跑仪器测试，闭环变慢且覆盖率下降。
//
// 为什么两个字母表都要：
//   - PKCE 的 code_challenge **必须**用 URL-safe 无填充（RFC 7636 §4.2）；
//   - 密文格式 v1|iv|ciphertext 用标准字母表，肉眼核对时不易与 '-' 混淆。
//
// 安全考量：
//   - 本文件**只做编码，不做加密**。Base64 是可逆的，绝不构成任何机密性保证；
//     任何「用 Base64 保护凭据」的想法都是错误的。
//   - [decode] 对非法字符抛 IllegalArgumentException（而不是静默丢弃）：
//     静默容忍会让被篡改的密文解出乱码，进而掩盖真正的完整性错误。
//   - 全程无日志、无全局可变状态，纯函数。
// ============================================================================

package com.awilern.chat.data.security

/**
 * 纯 Kotlin Base64 编解码器。
 *
 * 所有方法都是纯函数且线程安全（无共享可变状态）。
 */
object Base64Codec {

    /** 标准字母表（RFC 4648 §4），用于密文 */
    private const val STANDARD = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    /** URL-safe 字母表（RFC 4648 §5），用于 PKCE */
    private const val URL_SAFE = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    /**
     * 标准 Base64 编码，**带** '=' 填充。
     *
     * 用于 [AndroidSecretBox] 的 iv / ciphertext —— 填充让段长度恒为 4 的倍数，
     * 手工用 `cut -d'|' -f2` 之类的方式核对时更直观。
     */
    fun encodeStandard(data: ByteArray): String = encode(data, urlSafe = false, padding = true)

    /**
     * URL-safe Base64 编码，**不带**填充。
     *
     * RFC 7636 §4.2 明确要求 `BASE64URL-ENCODE`（无填充），
     * 多一个 '=' 服务端算出的 challenge 就对不上。
     */
    fun encodeUrlNoPad(data: ByteArray): String = encode(data, urlSafe = true, padding = false)

    /**
     * 解码。同时接受标准与 URL-safe 字母表，并自动忽略填充与换行。
     *
     * 宽容字母表是刻意的：密文可能经过 JSON、剪贴板、命令行等环节，
     * 其中某一环把 '+' 换成了 '-' 很常见，而两种字母表的 62/63 位含义等价，
     * 混用不影响数据正确性。
     *
     * @throws IllegalArgumentException 出现字母表外的字符时
     */
    fun decode(text: String): ByteArray {
        // 去掉填充与所有空白（DataStore / JSON 往返不会引入空白，但手工粘贴会）
        val cleaned = buildString(text.length) {
            for (c in text) {
                when {
                    c == '=' -> Unit                 // 填充对解码无意义，直接丢
                    c == '\n' || c == '\r' || c == ' ' || c == '\t' -> Unit
                    else -> append(c)
                }
            }
        }
        if (cleaned.isEmpty()) return ByteArray(0)

        // 每个 4 字符一组解出 3 字节；这里用位缓冲写法，天然支持不完整尾组。
        val out = ByteArray(cleaned.length * 3 / 4 + 3)
        var buffer = 0      // 位缓冲
        var bits = 0        // 缓冲里当前有效的位数
        var written = 0     // 已写出的字节数

        for (c in cleaned) {
            val value = valueOf(c)
            if (value < 0) {
                throw IllegalArgumentException("Base64 输入含非法字符：'$c'")
            }
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[written++] = ((buffer ushr bits) and 0xFF).toByte()
                // 关键：把已经消费掉的位清掉，避免 buffer 随输入长度无限左移而溢出。
                // 不清的话，虽然靠 & 0xFF 也能得到正确结果，但依赖了「溢出只影响高位」
                // 这种隐含前提 —— 显式截断更稳固，也让代码意图自明。
                buffer = buffer and ((1 shl bits) - 1)
            }
        }

        // written 才是真实长度；多分配的 3 字节是给尾组的余量
        return if (written == out.size) out else out.copyOf(written)
    }

    // ========================================================================
    // 内部
    // ========================================================================

    /**
     * 通用编码。
     *
     * @param urlSafe true 用 '-' '_'，false 用 '+' '/'
     * @param padding 是否补 '='。URL-safe 场景必须 false（RFC 7636）。
     */
    private fun encode(data: ByteArray, urlSafe: Boolean, padding: Boolean): String {
        if (data.isEmpty()) return ""

        val alphabet = if (urlSafe) URL_SAFE else STANDARD
        val builder = StringBuilder((data.size + 2) / 3 * 4)

        var i = 0
        while (i < data.size) {
            // 取三个字节，不足的用 -1 标记（-1 表示「这一位不存在」）
            val b0 = data[i].toInt() and 0xFF
            val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xFF else -1
            val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xFF else -1

            // 第 1 个字符：前 6 位
            builder.append(alphabet[b0 ushr 2])

            if (b1 < 0) {
                // 只剩 1 字节：第 2 个字符取 b0 的低 2 位 + 4 个 0
                builder.append(alphabet[(b0 and 0x03) shl 4])
                if (padding) builder.append("==")
            } else {
                // 第 2 个字符：b0 的低 2 位 + b1 的高 4 位
                builder.append(alphabet[((b0 and 0x03) shl 4) or (b1 ushr 4)])

                if (b2 < 0) {
                    // 只剩 2 字节
                    builder.append(alphabet[(b1 and 0x0F) shl 2])
                    if (padding) builder.append('=')
                } else {
                    // 第 3、4 个字符
                    builder.append(alphabet[((b1 and 0x0F) shl 2) or (b2 ushr 6)])
                    builder.append(alphabet[b2 and 0x3F])
                }
            }

            i += 3
        }

        return builder.toString()
    }

    /** 字符 → 6 bit 值；两种字母表都认，非法字符返回 -1 */
    private fun valueOf(c: Char): Int = when (c) {
        in 'A'..'Z' -> c - 'A'
        in 'a'..'z' -> c - 'a' + 26
        in '0'..'9' -> c - '0' + 52
        '+', '-' -> 62
        '/', '_' -> 63
        else -> -1
    }
}
