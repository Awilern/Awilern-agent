# 04 · Manifest 配置

这份文档解决「Manifest 里那些 intent-filter 和权限到底在干什么、怎么改成自己的域名、怎么验证改对了」。

---

## 1. 补丁里的 Manifest 与底座原版差在哪

| 项 | 底座原版 | 本项目 |
|---|---|---|
| Firebase 相关 `<meta-data>` 与 `google-services` | 有 | **删** |
| `android:name` 指向 Hilt 的 Application | 有 | 指向 `.App`（手写 DI） |
| 主 Activity 的 `launchMode` | 默认 `standard` | **`singleTask`**（深链回调必需） |
| 自定义 Scheme 回调 | 无 | **`dshagent://auth/callback`** |
| App Link 回调 | 无 | `https://example.com/app/auth`（默认不启用） |
| `allowBackup` | 默认 true | **`false`** + 两个备份排除规则文件 |
| `networkSecurityConfig` | 无 | **引用 `@xml/network_security_config`** |
| `usesCleartextTraffic` | 默认 | 显式 `false` |

完整文件在 `patch/AndroidManifest.xml`。如果只想把片段手工合进底座原清单（而不是整份替换），用 `patch/AndroidManifest.fragment.xml`——两者内容等价，**不要同时用**。

---

## 2. 完整配置（可直接对照改）

以下就是 `patch/AndroidManifest.xml` 的实质内容，逐段解释。

### 2.1 权限

```xml
<!-- 调用 OpenAI 兼容接口，必需 -->
<uses-permission android:name="android.permission.INTERNET" />
<!-- 用于在网络断开时给出友好提示，而非直接抛异常 -->
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
```

**只有这两条。** 本项目不读相册、不读通讯录、不定位、不后台驻留。如果后续看到有别的权限被加进来，多半是底座的残留或某个依赖偷偷合并的，查一下 `app/build/outputs/logs/manifest-merger-*.txt`。

### 2.2 `<application>` 上的安全开关

```xml
<application
    android:name=".App"
    android:allowBackup="false"
    android:dataExtractionRules="@xml/data_extraction_rules"
    android:fullBackupContent="@xml/backup_rules"
    android:networkSecurityConfig="@xml/network_security_config"
    android:usesCleartextTraffic="false"
    ... >
```

四个开关的分工：

| 属性 | 作用 | 为什么要 |
|---|---|---|
| `allowBackup="false"` | 第一道备份防线 | API Key 与登录令牌不该被系统备份带走 |
| `fullBackupContent="@xml/backup_rules"` | Android 11 及以下的显式排除 | 部分 ROM 会忽略 `allowBackup`，需要第二道 |
| `dataExtractionRules="@xml/data_extraction_rules"` | Android 12+ 的云备份与**换机迁移**排除 | 12 起用新文件，两者都得提供，否则旧系统不生效、新系统给 lint 警告 |
| `networkSecurityConfig` + `usesCleartextTraffic="false"` | 明文 HTTP 只对本机/局域网开放 | 本地 Ollama / LM Studio 跑在 `http://` 上，Android 9 起默认禁止明文，不配就直接连接失败 |

> `dataExtractionRules` 与 `fullBackupContent` **两个都要提供**。只给新的那个，Android 11 及以下不生效；只给旧的那个，Android 12+ 会告警。

### 2.3 主 Activity 的四个属性

```xml
<activity
    android:name=".ui.MainActivity"
    android:configChanges="orientation|screenSize|screenLayout|keyboardHidden|uiMode"
    android:exported="true"
    android:launchMode="singleTask"
    android:theme="@style/Theme.Awilern"
    android:windowSoftInputMode="adjustResize">
```

| 属性 | 为什么必须是这个值 |
|---|---|
| `launchMode="singleTask"` | **深链回调的硬要求。** 只有 `singleTask` 才能保证浏览器回调时复用已有实例、走 `onNewIntent`，不会在后台再堆一个 Activity，也不会把聊天页顶掉 |
| `exported="true"` | 必须。URL 由浏览器等其他应用拉起，不导出就收不到回调。API 31+ 带 intent-filter 的组件必须显式声明，否则 `Manifest merger failed` |
| `windowSoftInputMode="adjustResize"` | 键盘弹出时压缩窗口而不是平移，配合 Compose 的 `imePadding()` 才能正确顶起输入栏 |
| `configChanges` | 旋转/切换深色模式时不重建 Activity，避免正在流式生成的回答被打断 |

**`standard`（默认）与 `singleTask` 的实际差别**：

| 配置 | 点登录回调时会发生什么 |
|---|---|
| `standard`（默认） | 系统**新建一个 Activity 实例**，原来那个还在后台栈里。回调落在新实例上，`onCreate` 里拿得到参数，但原本的聊天界面状态没了，返回键还会退到一个空壳页面 |
| `singleTask` ✅ | **复用已有实例**，走 `onNewIntent`，界面状态完整保留，用户感觉是「回到刚才那个页面」 |

### 2.4 启动器入口

```xml
<intent-filter>
    <action android:name="android.intent.action.MAIN" />
    <category android:name="android.intent.category.LAUNCHER" />
</intent-filter>
```

标准入口，不用改。

---

## 3. 自定义 Scheme（默认方案，零配置）

```xml
<intent-filter>
    <action android:name="android.intent.action.VIEW" />
    <category android:name="android.intent.category.DEFAULT" />
    <category android:name="android.intent.category.BROWSABLE" />
    <data
        android:host="auth"
        android:path="/callback"
        android:scheme="dshagent" />
</intent-filter>
```

回调地址：`dshagent://auth/callback?code=xxx&state=yyy`

### 3.1 地址拆分

| 部分 | 值 | 说明 |
|---|---|---|
| scheme | `dshagent` | 建议不用 `dsh`，避免与将来官方 App 抢注 |
| host | `auth` | 注意 `dshagent://auth/callback` 里的 `auth` 是 **host**，不是 path |
| path | `/callback` | |
| 参数 | `code` / `state` / `error` / `access_token` | 由授权方回传 |

### 3.2 三个 category 缺一不可

| category / action | 少了会怎样 |
|---|---|
| `android.intent.action.VIEW` | 系统不认为这是在「打开一个 URI」 |
| `DEFAULT` | 系统不会把隐式 Intent 交给它 |
| `BROWSABLE` | 浏览器里的链接点不开它，点击报「找不到应用」——这是浏览器回调的关键 |

### 3.3 为什么选 `dshagent` 而不是 `dsh`

自定义 Scheme 在 Android 里是**全局唯一**的。如果官方 DSH App 先占了 `dsh://`，你的 App 就拿不到回调（或两者互相抢）。加个前缀能避开这个坑。这个选择没有技术上的对错，只是留个余地。

### 3.4 与代码的对应关系

这里的 `<data>` 必须与 `Config.dshRedirectUri` 的值**完全一致**（scheme + host + path），否则系统不会把回调交给本 App。默认值是：

```xml
<!-- app_config.xml -->
<string name="dsh_redirect_uri" translatable="false">dshagent://auth/callback</string>
```

`DshAuthManager.handleCallback` 的第 1 步就是拿 `uri.scheme` 和 `uri.host` 跟这个配置比。**改 Manifest 不改配置（或反过来），症状是「登录完回到 App 一点反应都没有」。**

### 3.5 承接回调的代码（与源码一致）

`patch/app/src/main/kotlin/com/awilern/chat/ui/MainActivity.kt` 的实际形状是这样——注意函数名是 `consumeAuthCallback`，协程挂在**应用级作用域** `AppGraph.instance.appScope` 上，不是 `lifecycleScope`：

```kotlin
override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    consumeAuthCallback(intent)          // 冷启动：App 没在运行时点回调
    setContent { AwilernTheme { AwilernApp() } }
}

override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)                    // 让 getIntent() 也返回最新值
    consumeAuthCallback(intent)          // 热启动：App 在后台时点回调
}

private fun consumeAuthCallback(intent: Intent?) {
    if (intent == null) return
    if (intent.action != Intent.ACTION_VIEW) return    // 只在 VIEW 时当回调
    val uri: Uri = intent.data ?: return

    AppGraph.instance.appScope.launch {                // 应用级作用域，不是 lifecycleScope
        runCatching {
            val handled = AppGraph.instance.authManager.handleCallback(uri)
            Logx.d(TAG, "auth callback handled=$handled")
        }.onFailure { Logx.w(TAG, "auth callback 处理异常", it) }
    }
}
```

三处设计意图，都值得照抄：

1. **`consumeAuthCallback` 里不做任何 URL 校验。** 是否属于本 App、state 是否匹配、是否过期，全部由 `DshAuthManager.handleCallback` 负责（契约第 11 节规定了校验顺序）。UI 层再校验一遍只会制造两套真相，将来改 `redirectUri` 时必然漏改一处。
2. **挂在 `appScope` 而不是 `lifecycleScope`。** 用户点完浏览器可能立刻切走、Activity 被系统回收，但令牌该落盘还得落盘。`handleCallback` 内部自己做 IO 切换，不会阻塞主线程。
3. **只用 `ACTION_VIEW` 判定。** 避免分享、搜索等 Intent 携带的 `data` 被误判成登录回调。

> 只写 `onCreate` 的后果：App 在后台时点回调完全没反应，用户以为登录失败。这是本项目最容易踩的坑。

### 3.6 ⚠️ 安全边界（务必理解）

**自定义 Scheme 不构成任何安全边界。**

- 任何 App 都能写一行代码拉起 `dshagent://auth/callback?...`
- 任何网页都能用 `<a href="dshagent://...">` 触发
- 系统不校验调用方身份，也无从校验

所以**不能**依赖 Scheme 做鉴权。真正的防线是下面三件事：

1. **`state` 随机串**：App 每次登录生成 32 字符随机 state，只有它能通过校验。伪造方不知道这个值，构造出的回调会被拒绝。比较用常量时间（`Pkce.constantTimeEquals`），防时序侧信道。
2. **PKCE `code_challenge`**：防止授权码被旁路截获后拿去换令牌。
3. **10 分钟 TTL + 用过即删**：暂存的 state 过期即作废，成功登录后立即清除，防重放。

三者的实现都在 `patch/app/src/main/kotlin/com/awilern/chat/auth/DshAuthManager.kt`，校验顺序是：**协议/主机 → state 常量时间比较 → TTL → error 参数 → 换令牌**。这个顺序有安全含义：顺序颠倒会导致「用别人的 state 触发错误分支」或「对过期请求发起 token 交换」。

完整的安全分析（含剩余风险）见 [05 §6.4 深链伪造](05-运行打包与安全风险.md#64-深链伪造)。

---

## 4. App Link（可选方案，需要自建域名）

默认是 `autoVerify="false"`，也就是**不生效**。这样配的好处：不配也能正常用 `dshagent://` 回调，登录不受影响。坏处：`https://` 链接不会进 App。

```xml
<intent-filter android:autoVerify="false">
    <action android:name="android.intent.action.VIEW" />
    <category android:name="android.intent.category.DEFAULT" />
    <category android:name="android.intent.category.BROWSABLE" />
    <data
        android:host="example.com"
        android:pathPrefix="/app/auth"
        android:scheme="https" />
</intent-filter>
```

### 4.0 什么时候值得开

自定义 Scheme 已经能用，App Link 只在这几种情况下有价值：

- 你想让 `https://你的域名/app/auth/callback` 这种**看起来正常**的链接直接进 App；
- 授权页部署在自己的域名下，回调也想走 https（避免某些浏览器对自定义 scheme 的拦截）；
- 想要系统级的「已验证」保障：App Link 会校验域名所有权，别人无法冒用。

### 4.1 assetlinks.json 模板

启用需要**四步全做**，缺一不可：

**第 1 步：改 Manifest** —— 两处 `example.com` 换成你的域名，`autoVerify` 改成 `"true"`。

**第 2 步：在域名根目录部署 `/.well-known/assetlinks.json`**

```json
[{
  "relation": ["delegate_permission/common.handle_all_urls"],
  "target": {
    "namespace": "android_app",
    "package_name": "com.awilern.chat",
    "sha256_cert_fingerprints": [
      "AA:BB:CC:DD:...:你的 release 签名指纹",
      "11:22:33:44:...:你的 debug 签名指纹"
    ]
  }
}]
```

四条要点：

- 必须能通过 `https://你的域名/.well-known/assetlinks.json` **直接**访问；
- `Content-Type` 必须是 `application/json`；
- **不要重定向**（301/302 会导致校验失败）；
- debug 与 release 签名指纹不同，**建议两个都列进去**。

`package_name` 必须与 `applicationId` 完全一致。**注意 debug 构建的 `applicationId` 是 `com.awilern.chat.debug`**（`app/build.gradle.kts` 里配了 `applicationIdSuffix = ".debug"`）。如果你要用 debug 包测 App Link，要么去掉这个后缀，要么在 assetlinks 里为 debug 单独写一条 `target`。

**第 3 步：取签名指纹**

```bash
# release 签名
keytool -list -v -keystore awilern.jks -alias awilern | grep SHA256

# debug 签名（默认在 ~/.android/debug.keystore，口令 android）
keytool -list -v -keystore ~/.android/debug.keystore \
  -alias androiddebugkey -storepass android | grep SHA256
```

keytool 输出的是 `SHA256: AA:BB:...`，要**去掉前面的 `SHA256:` 和空格**，只留冒号分隔的十六进制串。

**第 4 步：改配置里的回调地址**

```xml
<!-- app_config.xml -->
<string name="dsh_redirect_uri" translatable="false">https://你的域名/app/auth/callback</string>
```

再改 Manifest 里的 `android:host` 为同一个域名。**两处必须完全一致。**

### 4.2 验证命令

```bash
# 1) 重新触发校验（装上新包之后跑）
adb shell pm verify-app-links --re-verify com.awilern.chat

# 2) 看校验结果，正常应显示 verified
adb shell pm get-app-links com.awilern.chat

# 3) 端到端测试：用 https 链接拉起 App
adb shell am start -a android.intent.action.VIEW \
  -d "https://你的域名/app/auth/callback?code=test&state=test"
```

第 2 条命令的输出里，你能看到每个 host 的 `verification` 状态。常见失败原因与排查：

| 现象 | 原因 |
|---|---|
| `verification: 1024` / `legacy_failure` | assetlinks.json 拿不到（路径不对、被重定向、返回了 HTML、证书链不完整、指纹错） |
| `verification: 2048` 但只有部分 host 通过 | 某个 host 的 json 里缺指纹（debug/release 只加了一个） |
| 全部通过但链接还进浏览器 | `autoVerify` 还是 `"false"`；或 `pathPrefix` 与实际路径不匹配 |
| 全部通过但 App 闪退/无反应 | `dsh_redirect_uri` 没改成 https 版本，`handleCallback` 第 1 步判定「不归我管」返回 false |

### 4.3 没配好之前必须保持 `autoVerify="false"`

如果 `autoVerify="true"` 但 assetlinks 校验失败，系统会判定这个 App **不是**该域名的可信处理者，https 链接不会进 App——但 `dshagent://` 回调仍然正常工作，登录不受影响。

所以「先配 Scheme 跑通、再慢慢补 App Link」是完全可行的路径。**App Link 是纯增强项，建议先用自定义 Scheme 跑通，再考虑升级。**

### 4.4 App Link 比自定义 Scheme 强在哪

| 维度 | 自定义 Scheme | App Link |
|---|---|---|
| 归属验证 | **无**。任何 App 都能声明同一个 scheme，系统会弹「用哪个打开」 | 有。系统通过 assetlinks.json 验证域名与签名的绑定，**只有你能接管** |
| 其他 App 能否截获 | 能 | 不能（验证通过后） |
| Token 出现在 URL 里 | 是（直发模式） | 同样可以避免——配合 `dsh_direct_token=false` 走标准授权码 |
| 配置成本 | 零 | 需要域名 + 静态文件 + 签名指纹 |
| 需要 https | 否 | 是 |

如果你要认真做登录安全，App Link 是**应该补上**的一环。但即使只用 Scheme，`state` 校验仍然是有效的 CSRF 防线。

---

## 5. 改 Manifest 之后的必做检查

改完跑一遍，避免「改了却没生效」：

```bash
# 1) 静态自检：会检查 singleTask / dshagent / allowBackup / networkSecurityConfig
bash scripts/check.sh

# 2) 看最终合并结果（依赖也会往 Manifest 里合并权限）
./gradlew :app:processDebugMainManifest
cat app/build/intermediates/merged_manifest/debug/AndroidManifest.xml

# 3) 装上去手动验一次回调
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -a android.intent.action.VIEW -d "dshagent://auth/callback?state=test"
adb logcat -s Awilern/MainActivity:D Awilern/DshAuth:D
```

第 3 步的预期日志：`auth callback handled=true`（这条 URL 归本模块管），接着 `Awilern/DshAuth` 里出现 `state 不匹配，拒绝处理`——这是**正确行为**，说明六步校验的第 2 步生效了。

---

## 6. 常见问题速查

| 现象 | 原因 | 修法 |
|---|---|---|
| 浏览器点完回调没反应 | 少了 `singleTask` | 加 `launchMode="singleTask"` |
| App 在后台时点回调没反应 | 只处理了 `onCreate` | 补 `onNewIntent`（两条路径都要调 `handleCallback`） |
| 回调落在新页面、聊天记录没了 | 同上 | 同上 |
| 提示「找不到应用」 | 缺 `BROWSABLE` | 加 category |
| 装不上，报 `Manifest merger failed` | API 31+ 缺 `exported` | 加 `android:exported="true"` |
| 回调进了 App 但登录失败 | state 对不上 | 检查是否重复点登录（旧 state 已失效，只有最后一次有效）；或 `dsh_redirect_uri` 与 `<data>` 不一致 |
| 提示「回调校验失败（state 不匹配）」 | 同上 | 同上 |
| https 链接不进 App | `autoVerify` 校验失败 | 检查 `assetlinks.json`，或先退回自定义 Scheme |
| 授权页打不开 | 地址没填或域名不通 | 检查 `app_config.xml` 的 `dsh_authorize_url` |
| 连本地 Ollama 报明文被拦截 | 网段不在白名单 | 在 `network_security_config.xml` 加 `<domain>` |

---

## 7. 常见改动对照表

| 你想做的事 | 改哪些地方 |
|---|---|
| 换回调 scheme | Manifest 的 `android:scheme` + `app_config.xml` 的 `dsh_redirect_uri` + 中转页部署时传的 `redirect_uri` |
| 换回调路径 | Manifest 的 `android:path` + `app_config.xml` 的 `dsh_redirect_uri` |
| 换包名 | `app/build.gradle.kts` 的 `namespace` 与 `applicationId` + assetlinks 的 `package_name`。**改包名会导致已存数据读不到**（DataStore 文件在新包目录下），用户需要重填 API Key |
| 加 App Link 域名 | Manifest 两处 `example.com` + `autoVerify` + `dsh_redirect_uri` + 部署 assetlinks.json |
| 允许某个公网 http 域名 | `res/xml/network_security_config.xml` 的 `domain-config` 里加一条 `<domain includeSubdomains="true">` |
| 加新 Activity | 记得给它 `android:exported`（有 intent-filter 时必须显式声明，否则 targetSdk 31+ 直接编译失败） |

---

下一步：[05-运行打包与安全风险](05-运行打包与安全风险.md) —— 依赖、运行、签名、排错，以及必须读的安全风险章节。
