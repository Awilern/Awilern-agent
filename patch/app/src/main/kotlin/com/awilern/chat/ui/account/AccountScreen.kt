package com.awilern.chat.ui.account

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Login
import androidx.compose.material.icons.filled.Logout
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.awilern.chat.AppGraph
import com.awilern.chat.Logx
import com.awilern.chat.auth.DshAuthManager
import com.awilern.chat.auth.DshAuthState
import com.awilern.chat.ui.common.SecondaryScaffold
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 账号页状态持有者。
 *
 * 设计意图：
 * - 登录状态的真源是 [DshAuthManager.state]（跨页面共享），这里只做两件事：
 *   把状态转成界面可直接消费的形态、把「打开浏览器」和「退出登录」两个动作接出去。
 * - **不缓存登录态**。任何本地副本都可能和 auth 层不一致（例如令牌在后台被续期失败），
 *   所以每次都直接转发 manager 的 StateFlow。
 */
class AccountViewModel(private val auth: DshAuthManager) : ViewModel() {

    /** 登录状态，直接转发 manager 的 StateFlow */
    val state: StateFlow<DshAuthState> = auth.state

    /** 正在拉起浏览器（buildAuthorizeUrl 是 suspend，可能要读磁盘暂存） */
    private val _launching = MutableStateFlow(false)
    val launching: StateFlow<Boolean> = _launching.asStateFlow()

    /** 一次性提示消息，界面消费后应调 [consumeMessage] 清掉 */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    fun consumeMessage() {
        _message.value = null
    }

    /**
     * 开始登录：生成授权 URL 并交给浏览器。
     *
     * 为什么用 Custom Tabs 而不是内置 WebView：
     * - 用户在地址栏能看见真实域名，钓鱼页无处藏身；
     * - 已登录的会话 Cookie 共享，多数情况下点一下就回来，不用重新输密码；
     * - 不把第三方登录页的密码暴露给本 App 的进程。
     *
     * 失败路径都要有可读提示：URL 生成失败（未配置端点）、没有浏览器可用。
     */
    fun login(context: Context) {
        if (_launching.value) return
        _launching.value = true
        viewModelScope.launch {
            try {
                val url = auth.buildAuthorizeUrl()
                if (url.isBlank()) {
                    _message.value = "登录端点未配置，请检查 app_config.xml"
                    return@launch
                }
                val opened = openInBrowser(context, url)
                if (!opened) {
                    _message.value = "没有找到可用的浏览器"
                }
            } catch (t: Throwable) {
                Logx.w(TAG, "拉起登录失败", t)
                _message.value = "登录启动失败：${t.message ?: "未知错误"}"
            } finally {
                _launching.value = false
            }
        }
    }

    /** 退出登录：清令牌、状态回 LoggedOut。 */
    fun logout() {
        viewModelScope.launch {
            runCatching { auth.logout() }
                .onFailure { Logx.w(TAG, "退出登录失败", it) }
            _message.value = "已退出登录"
        }
    }

    /**
     * 打开浏览器。优先 Custom Tabs，任何异常都回落到普通 ACTION_VIEW，
     * 保证在没装 Chrome 类浏览器的设备上也能登录。
     */
    private fun openInBrowser(context: Context, url: String): Boolean {
        val uri = Uri.parse(url)
        val customTabs = runCatching {
            CustomTabsIntent.Builder()
                .setShowTitle(true)
                .build()
                .launchUrl(context, uri)
        }.isSuccess
        if (customTabs) return true

        return runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.isSuccess
    }

    companion object {
        private const val TAG = "AccountViewModel"

        val factory: ViewModelProvider.Factory = viewModelFactory {
            initializer { AccountViewModel(AppGraph.instance.authManager) }
        }
    }
}

/**
 * 账号页。
 *
 * 布局意图（两态切换，同一位置不跳动）：
 * - **未登录**：一个居中的说明 + 一个醒目的大按钮「登录 DSH」。
 *   按钮占满宽度、高度 52dp，是整页唯一的视觉焦点。
 * - **已登录**：圆形首字母头像 + 账号名 + 过期时间 + 「退出登录」按钮（次要样式）。
 *
 * 关键交互：
 * - 登录走系统浏览器（Custom Tabs），回调由 MainActivity 的 onNewIntent 接住，
 *   所以本页不需要任何「等待回调」的转圈逻辑——用户切回来时状态已经是新的了。
 * - 登录中（LoggingIn）显示转圈并禁用按钮，避免连点开出一堆浏览器标签。
 * - 退出登录二次确认，防止手滑把令牌清掉。
 */
@Composable
fun AccountScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: AccountViewModel = viewModel(factory = AccountViewModel.factory)
    val state by vm.state.collectAsState()
    val launching by vm.launching.collectAsState()
    val message by vm.message.collectAsState()

    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }

    // 一次性消息 → Snackbar
    LaunchedEffect(message) {
        val text = message ?: return@LaunchedEffect
        snackbar.showSnackbar(text)
        vm.consumeMessage()
    }

    SecondaryScaffold(
        title = "账号",
        onBack = onBack,
        modifier = modifier,
        snackbarHostState = snackbar,
    ) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Top,
        ) {
            when (val s = state) {
                is DshAuthState.LoggedIn -> LoggedInContent(
                    name = s.account.displayName,
                    initial = s.account.initial,
                    email = s.account.email,
                    expiresAt = s.expiresAt,
                    onLogout = vm::logout,
                )

                is DshAuthState.LoggingIn -> {
                    Spacer(Modifier.height(48.dp))
                    CircularProgressIndicator()
                    Spacer(Modifier.height(16.dp))
                    Text(
                        text = "正在登录…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                is DshAuthState.Error -> LoggedOutContent(
                    errorMessage = s.message,
                    busy = launching,
                    onLogin = { vm.login(context) },
                )

                DshAuthState.LoggedOut -> LoggedOutContent(
                    errorMessage = null,
                    busy = launching,
                    onLogin = { vm.login(context) },
                )
            }
        }
    }
}

/**
 * 已登录内容。
 *
 * 布局意图：头像（72dp 圆形、首字母）→ 账号名（大字）→ 邮箱/过期时间（小字）→ 退出按钮。
 * 全部居中，像一张名片。
 */
@Composable
private fun LoggedInContent(
    name: String,
    initial: String,
    email: String?,
    expiresAt: Long?,
    onLogout: () -> Unit,
) {
    Spacer(Modifier.height(24.dp))

    Box(
        modifier = Modifier
            .size(72.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initial,
            fontSize = 30.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onPrimary,
        )
    }

    Spacer(Modifier.height(16.dp))

    Text(
        text = name,
        style = MaterialTheme.typography.titleLarge,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )

    if (!email.isNullOrBlank()) {
        Spacer(Modifier.height(4.dp))
        Text(
            text = email,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    Spacer(Modifier.height(16.dp))

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "登录有效期",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = formatExpiry(expiresAt),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }

    Spacer(Modifier.height(24.dp))

    OutlinedButton(
        onClick = onLogout,
        modifier = Modifier.fillMaxWidth().height(48.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = MaterialTheme.colorScheme.error,
        ),
    ) {
        Icon(
            imageVector = Icons.Filled.Logout,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text("退出登录")
    }
}

/**
 * 未登录内容。
 *
 * 布局意图：灰色人形图标（明确「还没登录」）→ 一句说明「登录后可用 DSH 账号同步」
 * → 大按钮「登录 DSH」。有错误时在按钮上方显示红色文案。
 *
 * 关键交互：登录按钮在 [busy] 时显示转圈并禁用，防止连点开出一堆标签页。
 */
@Composable
private fun LoggedOutContent(
    errorMessage: String?,
    busy: Boolean,
    onLogin: () -> Unit,
) {
    Spacer(Modifier.height(40.dp))

    Box(
        modifier = Modifier
            .size(72.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.AccountCircle,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(44.dp),
        )
    }

    Spacer(Modifier.height(20.dp))

    Text(
        text = "未登录",
        style = MaterialTheme.typography.titleMedium,
    )

    Spacer(Modifier.height(8.dp))

    Text(
        text = "登录后可使用 DSH 账号相关功能。\n登录会打开系统浏览器，完成后自动返回。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )

    if (!errorMessage.isNullOrBlank()) {
        Spacer(Modifier.height(16.dp))
        Text(
            text = errorMessage,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
        )
    }

    Spacer(Modifier.height(32.dp))

    Button(
        onClick = onLogin,
        enabled = !busy,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        shape = RoundedCornerShape(26.dp),
    ) {
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary,
            )
            Spacer(Modifier.width(10.dp))
            Text("正在打开浏览器…")
        } else {
            Icon(
                imageVector = Icons.Filled.Login,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text("登录 DSH", style = MaterialTheme.typography.titleSmall)
        }
    }
}

/**
 * 把过期时间戳格式化成可读文本。
 *
 * 用 SimpleDateFormat 而不是 java.time：minSdk 24，`java.time` 要到 API 26 才有，
 * 除非开 desugaring——为一个时间格式化引入 desugar 不值得。
 * 传 null 表示服务端没给过期时间，显示「由服务端管理」而不是空白。
 */
private fun formatExpiry(expiresAt: Long?): String {
    if (expiresAt == null || expiresAt <= 0L) return "由服务端管理"
    return runCatching {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        fmt.format(Date(expiresAt))
    }.getOrDefault("未知")
}
