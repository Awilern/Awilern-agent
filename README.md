# Awilern Chat · 交付说明

一个完全本地化的 Android 聊天 App：基于 MIT 许可的开源底座改造，接任意 OpenAI 兼容接口，对话数据只存在手机本地，带社群页、打赏页、全屏水印、提示词管理与 DSH 登录链路。

---

## 这个文件夹里有什么

```
dsh-chat-agent/
├── README.md          ← 你在读这份
├── docs/              五份交付文档 + 接口契约 + 登录中转页
├── patch/             要覆盖进底座的全部内容（构建配置、34 个源码文件、5 个单测、资源）
└── scripts/           apply-patch.sh（一键打补丁）、check.sh（静态自检）
```

**`patch/` 不是可独立编译的 Android 工程。** 它是一叠「要覆盖到目标工程里」的文件，必须先 clone 底座再套上去。

---

## 交付顺序索引

按这个顺序读，每一步都建立在前面读完的基础上。

| # | 文档 | 解决什么问题 | 什么时候读 |
|---|---|---|---|
| ① | [01-底座仓库与拉取流程](docs/01-底座仓库与拉取流程.md) | 三个候选仓库怎么选、怎么克隆、怎么打补丁、怎么清理、退路是什么 | **动手第一步** |
| ② | [02-项目目录结构](docs/02-项目目录结构.md) | 每个文件是干什么的、哪些来自底座、哪些是新增 | clone 完、想看代码之前 |
| ③ | [03-新增功能实现](docs/03-新增功能实现.md) | 社群/打赏/水印/提示词/system 注入/登录链路/登录态，各自的设计取舍 | 想改功能时 |
| ④ | [04-Manifest配置](docs/04-Manifest配置.md) | Scheme 与 App Link 怎么配、assetlinks.json 模板、怎么验证 | 登录跑不通、要换域名时 |
| ⑤ | [05-运行打包与安全风险](docs/05-运行打包与安全风险.md) | 依赖清单、环境要求、运行步骤、打包签名、排错，**末尾的安全风险章节必读** | 打包发布之前 |

另外两份不是交付文档，但很重要：

- [`docs/CONTRACT.md`](docs/CONTRACT.md) —— 接口契约，全部模块签名的唯一事实来源。**改代码前先读它。**
- [`docs/dsh-auth-relay/index.html`](docs/dsh-auth-relay/index.html) —— DSH 登录静态中转页，单文件、纯前端，拖到任意静态托管就能用。

---

## 快速开始（3 步）

### 第 1 步：打补丁

```bash
# 克隆 MIT 底座
git clone https://github.com/lambiengcode/compose-chatgpt-kotlin-android-chatbot.git awilern-chat

# 套用本项目补丁（在 dsh-chat-agent 目录里执行）
bash scripts/apply-patch.sh /绝对路径/awilern-chat

cd awilern-chat

# 删掉底座的旧界面包（已不被引用，留着只会在编译时报错）
rm -rf app/src/main/java/com/chatgptlite
```

脚本会自动备份被覆盖的文件到 `.awilern-backup-<时间戳>/`，并把 gradle wrapper 指向 8.9。

### 第 2 步：填配置

打开 `app/src/main/res/values/app_config.xml`，改掉里面的占位值。**最少要改四个**：QQ 群号、TG 群链接、收款码资源名、DSH 授权页地址。详见下面的[配置填写点](#配置填写点)。

资源变更不进热重载，改完必须重新编译。

### 第 3 步：编译安装

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

首次同步会下载约 1–2 GB 依赖，慢是正常的。装好后在设置页填接口地址、模型名、API Key，点「测试连接」验证。

---

## 配置填写点

### 主表：`app/src/main/res/values/app_config.xml`

全部「需要你自己填」的东西集中在**这一个文件**。改 `app_config.xml` 就够，不用翻 Kotlin 源码。

| 资源名 | 含义 | 默认值（占位） | 要不要改 |
|---|---|---|---|
| `dsh_authorize_url` | 浏览器打开的授权页地址 | `https://example.github.io/dsh-auth-relay/index.html` | **必改**（部署中转页后填真实地址） |
| `dsh_token_url` | 用 code 换 token 的接口 | 空 | 仅标准 OAuth 模式（`dsh_direct_token=false`）时需要 |
| `dsh_client_id` | 客户端标识 | `awilern-android` | 一般不用改，但要与授权页看到的一致 |
| `dsh_redirect_uri` | 回调地址 | `dshagent://auth/callback` | **必须与 Manifest 的 `<data>` 完全一致**，改一边必须改另一边 |
| `dsh_scope` | 申请的权限范围 | `openid profile` | 一般不用改 |
| `dsh_direct_token`（bool） | `true` = 回调直接带 token；`false` = 标准授权码 + PKCE | `true` | 用自带中转页就保持 `true`；自建服务改成 `false` |
| `community_qq_group` | QQ 群号，**只填数字** | `123456789` | **必改** |
| `community_tg_url` | TG 群链接，**必须以 `https://t.me/` 开头** | `https://t.me/your_group` | **必改** |
| `donate_title` | 打赏页标题 | `支持开发` | 可选 |
| `donate_description` | 打赏页说明文案 | 一段中文说明 | 可选 |
| `donate_qr_res` | 收款码的**资源名**（不带扩展名） | `donate_qr` | 换图但保持文件名就不用改 |
| `default_base_url` | 默认接口根地址 | `https://api.openai.com/v1` | 可选（用户可在设置页覆盖） |
| `default_model` | 默认模型名 | `gpt-4o-mini` | 可选（用户可在设置页覆盖） |

### 另外三个填写点（不在 app_config.xml 里）

| 东西 | 放哪里 | 说明 |
|---|---|---|
| **收款码图片** | `app/src/main/res/drawable/donate_qr.png` | 同名 `.png` 会优先于补丁自带的 `donate_qr.xml` 占位图，代码一行不用改 |
| **应用名** | `app/src/main/res/values/strings.xml` 的 `app_name` | 已是 `Awilern`，要换品牌名改这里 |
| **签名密码** | 工程的 `gradle.properties`（**不要提交**），或更好：`~/.gradle/gradle.properties` | 见 [05 §6.6](docs/05-运行打包与安全风险.md#66-keystore-提交风险) |

### 读取链路

```
res/values/app_config.xml  ←  你改这里
        ↓
Config.kt                  ←  唯一读取入口（buildConfigField 优先，资源兜底，都空用默认值）
        ↓
UiConfig（ui/common/Ui.kt）←  把资源名解析成资源 id（收款码需要）
        ↓
各界面
```

**不要在 UI 里自己写 `getIdentifier`**——那会造出两套配置真相，改配置时必漏改一处。加新的配置项时，`Config.kt` 与 `app_config.xml` 两处同步加。

---

## 关键数字

| 项 | 值 |
|---|---|
| 主源码 | 34 个文件 / 8231 行 |
| 单测 | 5 个文件 / 1394 行 / **125 个用例全绿** |
| 编译验证 | `compileDebugKotlin` **0 个 Kotlin 错误**（独立工程 + 真实 clone 底座两轮验证） |
| 技术栈 | Kotlin 2.1.0 / AGP 8.7.3 / Gradle 8.9 / Compose BOM 2025.01.00 / minSdk 24 / compileSdk 35 |
| 底座 | MIT 许可，259 star，最后提交 2024-11 |

> 编译验证环境有一处限制：本机 aapt2 是 2.19 版、读不了 Android 35 资源表，所以 `processDebugResources` 会失败。这是**容器环境的工具版本问题，不是代码问题**，你在自己电脑上用 Android Studio 不会遇到。详见 [05 §5.1](docs/05-运行打包与安全风险.md#51-编译验证的实测结论)。

---

## 改完代码后的自检

```bash
bash scripts/check.sh                # 静态自检 9 项：缺文件、硬编码密钥、包名、Manifest 关键属性、单测是否在位
./gradlew compileDebugKotlin         # 编译验证
./gradlew testDebugUnitTest          # 125 个单测
```

`check.sh` 不编译也能跑，几十秒出结果，适合改完一小块就过一遍。

---

## 三件必须先知道的事

### 1. DSH 目前没有公开的 OAuth 端点

已上网核查多轮：`deepseek.com/harness` 只有下载入口没有登录页；`api.deepseek.com` 只接受 API Key；`dsh.ai` 不可达；`deepseekharness.com` 是待售域名。

所以登录模块做成「**可配置端点 + 自带静态中转页**」，默认走 `docs/dsh-auth-relay/index.html`。这不是没写完，是现实如此。将来官方出了端点，只改 `app_config.xml` 三个值，App 代码零改动。完整分析见 [03 §6](docs/03-新增功能实现.md#6-dsh-登录链路)。

### 2. 换手机后要重填 API Key，这是故意的

`allowBackup="false"` + 两个备份排除规则，保证凭据不会被云备份、ROM 云同步、换机助手带走。代价是聊天记录与提示词也不跟着走。

想迁提示词可以手工拷 `filesDir/prompts.json`（格式化 JSON，可读可编辑）。这是刻意留的后路。

### 3. 水印不防截屏

它只提高「截图被直接挪用」的成本（溯源/威慑），拦不住有心人。真要用 `FLAG_SECURE` 才能让截屏变黑，但那样用户自己也截不了图。取舍分析见 [05 §6.5](docs/05-运行打包与安全风险.md#65-水印不防截屏)。

---

## 打包发布之前

**必读** [05 文档的安全风险章节](docs/05-运行打包与安全风险.md#6-安全风险)，七条逐条按「现状 / 影响 / 缓解 / 剩余风险」写清：

1. API Key 加密的剩余风险
2. 备份规则
3. 日志泄漏
4. 深链伪造
5. 水印不防截屏
6. keystore 提交风险
7. GPL 备选方案提示

05 文档末尾还有一份「交付前自查表」，逐条打勾再发出去。

---

## 许可

本项目基于 [`lambiengcode/compose-chatgpt-kotlin-android-chatbot`](https://github.com/lambiengcode/compose-chatgpt-kotlin-android-chatbot)（**MIT**）改造。分发时保留底座的版权声明与 `LICENSE` 文件即可，可以闭源、可以换皮、可以商用。

如果你改用 GPL-3.0 的备选底座，整个衍生作品必须同样以 GPL 开源且提供源代码——闭源上架基本不可行。详见 [05 §6.7](docs/05-运行打包与安全风险.md#67-gpl-备选方案提示)。
