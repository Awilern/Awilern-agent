// ============================================================================
// DshAccountTest.kt —— 账号模型的兜底链与 JSON 往返
// ============================================================================
// 覆盖契约第 15 节：displayName 兜底链、toJson/fromJson 往返。
//
// 这两件事看起来琐碎，但直接决定账号页长什么样：
//   - displayName 返回空串 → 界面上是一片空白，用户以为坏了；
//   - fromJson 在畸形输入上抛异常 → 登录回调里崩掉，用户永远登不进去。
// 所以断言都写到「具体字符串」与「具体 null」这一级。
// ============================================================================

package com.awilern.chat

import com.awilern.chat.auth.DshAccount
import com.awilern.chat.auth.DshAuthState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DshAccountTest {

    // ========================================================================
    // 1. displayName 兜底链：name → email → id → "已登录 DSH"
    // ========================================================================

    @Test
    fun `有 name 时用 name`() {
        val account = DshAccount(id = "u1", name = "阿维", email = "a@b.com")
        assertEquals("阿维", account.displayName)
    }

    @Test
    fun `没有 name 时用 email`() {
        val account = DshAccount(id = "u1", name = null, email = "a@b.com")
        assertEquals("a@b.com", account.displayName)
    }

    @Test
    fun `name 与 email 都没有时用 id`() {
        val account = DshAccount(id = "user-42", name = null, email = null)
        assertEquals("user-42", account.displayName)
    }

    @Test
    fun `全空时兜底为已登录 DSH`() {
        // 这条最关键：displayName 绝不能是空串，否则界面一片空白
        val account = DshAccount()
        assertEquals("已登录 DSH", account.displayName)
        assertTrue("displayName 不应为空", account.displayName.isNotEmpty())
    }

    @Test
    fun `空白串被跳过而不显示成空白`() {
        // 服务端回 "name": "  " 是常见情况，直接显示会是一行空白
        val account = DshAccount(name = "   ", email = "\t\n", id = "  ")
        assertEquals("已登录 DSH", account.displayName)
    }

    @Test
    fun `name 首尾空白被 trim`() {
        assertEquals("阿维", DshAccount(name = "  阿维  ").displayName)
    }

    @Test
    fun `兜底链顺序完整走一遍`() {
        // name 有值 → name
        assertEquals("N", DshAccount(id = "I", name = "N", email = "E").displayName)
        // name 空 → email
        assertEquals("E", DshAccount(id = "I", name = "", email = "E").displayName)
        // name/email 空 → id
        assertEquals("I", DshAccount(id = "I", name = "", email = "").displayName)
        // 全空 → 常量兜底
        assertEquals("已登录 DSH", DshAccount(id = "", name = "", email = "").displayName)
    }

    // ========================================================================
    // 2. initial
    // ========================================================================

    @Test
    fun `initial 取首字符并大写`() {
        assertEquals("A", DshAccount(name = "alice").initial)
        // email 兜底时取邮箱首字母
        assertEquals("B", DshAccount(email = "bob@example.com").initial)
    }

    @Test
    fun `中文首字符原样保留`() {
        // CJK 没有大小写概念，uppercase 是恒等变换
        assertEquals("阿", DshAccount(name = "阿维").initial)
    }

    @Test
    fun `全空账号的 initial 不为空`() {
        val initial = DshAccount().initial
        assertEquals("已", initial)
        assertTrue("initial 不应为空", initial.isNotEmpty())
    }

    @Test
    fun `initial 是单个字符而不是半个 emoji`() {
        // 用 codePointAt 而非 first()：emoji 是代理对，first() 会拿到半个字符
        val initial = DshAccount(name = "😀用户").initial
        // 结果长度按码点算应为 1 个字符（2 个 Char 构成代理对）
        assertEquals(
            "应当是一个完整码点",
            1,
            initial.codePointCount(0, initial.length),
        )
    }

    // ========================================================================
    // 3. toJson / fromJson 往返
    // ========================================================================

    @Test
    fun `toJson 后 fromJson 完整还原`() {
        val original = DshAccount(id = "u-123", name = "阿维", email = "a@b.com")
        val restored = DshAccount.fromJson(original.toJson())

        assertEquals(original, restored)
        assertEquals("u-123", restored!!.id)
        assertEquals("阿维", restored.name)
        assertEquals("a@b.com", restored.email)
    }

    @Test
    fun `空字段往返后仍是 null`() {
        val original = DshAccount(name = "只有名字")
        val restored = DshAccount.fromJson(original.toJson())!!

        assertEquals("只有名字", restored.name)
        assertNull(restored.id)
        assertNull(restored.email)
    }

    @Test
    fun `全空账号往返成功`() {
        // 「已登录但服务端没给资料」是合法状态，必须能存能读
        val restored = DshAccount.fromJson(DshAccount().toJson())!!
        assertEquals(DshAccount(), restored)
        assertEquals("已登录 DSH", restored.displayName)
    }

    @Test
    fun `toJson 省略空字段`() {
        // 空字段不写进 JSON：省字节，也让人肉查看时更干净
        val jsonText = DshAccount(name = "x").toJson()
        assertFalse("不该包含 id 键", jsonText.contains("\"id\""))
        assertFalse("不该包含 email 键", jsonText.contains("\"email\""))
        assertTrue(jsonText.contains("\"name\""))
    }

    @Test
    fun `特殊字符在 JSON 里被正确转义`() {
        // 名字里带引号/反斜杠/换行，序列化很容易在这里出错
        val tricky = DshAccount(name = "他说\"你好\" \\ 换行\n结尾")
        val restored = DshAccount.fromJson(tricky.toJson())
        assertEquals(tricky.name, restored!!.name)
    }

    @Test
    fun `中文与 emoji 往返不乱码`() {
        val account = DshAccount(id = "id-😀", name = "用户😀名", email = "中文@例子.com")
        assertEquals(account, DshAccount.fromJson(account.toJson()))
    }

    @Test
    fun `fromJson 对未知字段宽容`() {
        // 将来服务端多返回字段时，不能因此读不出来
        val json = """{"id":"u1","name":"阿维","email":"a@b.com","avatar":"https://x/y.png","vip":true}"""
        val account = DshAccount.fromJson(json)!!
        assertEquals("u1", account.id)
        assertEquals("阿维", account.name)
        assertEquals("a@b.com", account.email)
    }

    // ========================================================================
    // 4. fromJson 的健壮性（外部输入，必须不抛异常）
    // ========================================================================

    @Test
    fun `fromJson 对 null 与空串返回 null`() {
        assertNull(DshAccount.fromJson(null))
        assertNull(DshAccount.fromJson(""))
        assertNull(DshAccount.fromJson("   "))
    }

    @Test
    fun `fromJson 对非法 JSON 返回 null 而不抛异常`() {
        // 账号信息的来源是不可信的外部输入，畸形数据不能把 App 搞崩
        assertNull(DshAccount.fromJson("{坏 JSON"))
        assertNull(DshAccount.fromJson("not json at all"))
        assertNull(DshAccount.fromJson("null"))
    }

    @Test
    fun `fromJson 对非对象 JSON 返回 null`() {
        assertNull(DshAccount.fromJson("[]"))
        assertNull(DshAccount.fromJson("[1,2,3]"))
        assertNull(DshAccount.fromJson("\"就是一个字符串\""))
        assertNull(DshAccount.fromJson("42"))
    }

    @Test
    fun `fromJson 对字段类型不符时不崩溃`() {
        // 不可信输入：某个字段类型不对不该让整个解析失败。
        // 这里的实际行为是：
        //   - 数字 id → 转成字符串 "42"（服务端用数字 id 很常见，这是有用的兼容）
        //   - 对象类型的 name → 不是 JsonPrimitive，按缺失处理 → null
        //   - 布尔 email → 转成 "true"（虽然无意义，但不该崩）
        val account = DshAccount.fromJson("""{"id":42,"name":{"x":1},"email":true}""")!!

        assertEquals("42", account.id)
        assertNull(account.name)
        assertEquals("true", account.email)
        // 关键：整个过程不抛异常
    }

    @Test
    fun `fromJson 遇到 JSON null 字段时按缺失处理`() {
        val account = DshAccount.fromJson("""{"id":null,"name":null,"email":null}""")!!
        assertNull(account.id)
        assertNull(account.name)
        assertNull(account.email)
        assertEquals("已登录 DSH", account.displayName)
    }

    @Test
    fun `fromJson 把空白字段归一成 null`() {
        val account = DshAccount.fromJson("""{"name":"   ","email":""}""")!!
        assertNull(account.name)
        assertNull(account.email)
    }

    @Test
    fun `区分解析失败与无资料`() {
        // 这两者的处理方式完全不同：
        //   解析失败（null）→ 本地密文坏了，该清空重登
        //   无资料（DshAccount()）→ 登录是好的，只是没资料展示
        assertNull(DshAccount.fromJson("垃圾"))
        assertEquals(DshAccount(), DshAccount.fromJson("{}"))
    }
}

// ============================================================================
// 顺带覆盖登录状态机的几个不变量
// ============================================================================
// 放在同一个文件里：状态机与账号模型是同一次登录的产物，
// 放一起读比拆两个文件更容易看出「账号 → 状态」的对应关系。

class DshAuthStateTest {

    @Test
    fun `LoggedIn 携带账号与过期时间`() {
        val account = DshAccount(name = "阿维")
        val state = DshAuthState.LoggedIn(account = account, expiresAt = 1234567890L)

        assertEquals(account, state.account)
        assertEquals(1234567890L, state.expiresAt)
    }

    @Test
    fun `LoggedIn 的过期时间可以为 null`() {
        // 直发 token 模式把 API Key 当 token 用，服务端不给 expires_in
        val state = DshAuthState.LoggedIn(account = DshAccount(), expiresAt = null)
        assertNull(state.expiresAt)
        assertEquals("已登录 DSH", state.account.displayName)
    }

    @Test
    fun `Error 携带可读中文文案`() {
        val state = DshAuthState.Error("回调校验失败（state 不匹配）")
        assertEquals("回调校验失败（state 不匹配）", state.message)
        assertTrue(state.message.isNotEmpty())
    }

    @Test
    fun `单例状态是同一个对象`() {
        // data object 保证同一个实例，UI 里用 == 判断状态切换才可靠
        assertEquals(DshAuthState.LoggedOut, DshAuthState.LoggedOut)
        assertEquals(DshAuthState.LoggingIn, DshAuthState.LoggingIn)
        // 不同状态必须不相等，否则 UI 的 when 分支会串
        assertNotEquals(DshAuthState.LoggedOut, DshAuthState.LoggingIn)
        assertNotEquals(DshAuthState.LoggedOut, DshAuthState.Error("x"))
    }
}
