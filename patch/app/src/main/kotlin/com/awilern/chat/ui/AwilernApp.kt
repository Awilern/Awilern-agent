package com.awilern.chat.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.awilern.chat.AppGraph
import com.awilern.chat.data.chat.Conversation
import com.awilern.chat.data.prefs.AppSettings
import com.awilern.chat.ui.account.AccountScreen
import com.awilern.chat.ui.chat.ChatScreen
import com.awilern.chat.ui.chat.ChatViewModel
import com.awilern.chat.ui.common.WatermarkOverlay
import com.awilern.chat.ui.community.CommunityScreen
import com.awilern.chat.ui.donate.DonateScreen
import com.awilern.chat.ui.drawer.AppDrawerContent
import com.awilern.chat.ui.prompts.PromptEditScreen
import com.awilern.chat.ui.prompts.PromptListScreen
import com.awilern.chat.ui.settings.SettingsScreen
import kotlinx.coroutines.launch

/**
 * App 根界面。
 *
 * 布局意图（三层堆叠，顺序很关键）：
 * 1. 最底：[ModalNavigationDrawer] 包住 [NavHost]，抽屉从左滑出、宽 300dp；
 * 2. 中间：路由内容；
 * 3. **最顶：[WatermarkOverlay]**，铺满全屏并盖在所有页面之上。
 *
 * 为什么水印放最外层而不是各页面里：
 * 放页面里意味着每加一个页面都要记得加一次，漏一个就有一张干净截图能流出去。
 * 放最外层只写一次，且它用 `drawWithCache` 绘制、不参与命中测试，
 * 盖在上面也不会挡住任何点击或滚动。
 *
 * 关键交互：
 * - 抽屉里六个入口点完都自动关抽屉，否则会盖住刚跳过去的页面。
 * - 会话列表与登录态直接订阅 [AppGraph] 的 Flow，抽屉里永远是实时数据。
 * - 新建对话时把聊天目的地从返回栈里清掉再重进，避免连点十次堆十层。
 */
@Composable
fun AwilernApp() {
    val graph = remember { AppGraph.instance }
    val navController = rememberNavController()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    // 抽屉数据：会话列表（按 updatedAt 倒序由仓库保证）
    val conversations by graph.conversationStore.conversations()
        .collectAsState(initial = emptyList<Conversation>())

    // 登录态：抽屉账号卡与账号页共用
    val authState by graph.authManager.state.collectAsState()

    // 水印开关：从设置里读，设置页改了立刻生效
    val settings by graph.settings.settings
        .collectAsState(initial = AppSettings())

    // 当前路由参数，用于抽屉高亮当前会话
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentConversationId = backStackEntry?.arguments?.getString(Routes.ARG_CONVERSATION_ID)

    /** 关抽屉再跳转：先关再跳，两段动画不打架。 */
    fun navigateAndClose(route: String) {
        scope.launch { drawerState.close() }
        navController.navigate(route) { launchSingleTop = true }
    }

    /** 回到一个干净的新对话页：把旧的聊天目的地从返回栈里摘掉。 */
    fun gotoNewChat() {
        scope.launch { drawerState.close() }
        navController.navigate(Routes.chat()) {
            popUpTo(Routes.CHAT_PATTERN) { inclusive = true }
            launchSingleTop = true
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = true,
        drawerContent = {
            AppDrawerContent(
                conversations = conversations,
                currentConversationId = currentConversationId,
                authState = authState,
                onSelectConversation = { id ->
                    scope.launch { drawerState.close() }
                    navController.navigate(Routes.chat(id)) { launchSingleTop = true }
                },
                onDeleteConversation = { id ->
                    scope.launch {
                        graph.conversationStore.delete(id)
                        // 删掉的正是当前会话 → 退回新对话，避免停留在已不存在的会话上
                        if (id == currentConversationId) gotoNewChat()
                    }
                },
                onNewConversation = { gotoNewChat() },
                onOpenPrompts = { navigateAndClose(Routes.PROMPTS) },
                onOpenSettings = { navigateAndClose(Routes.SETTINGS) },
                onOpenCommunity = { navigateAndClose(Routes.COMMUNITY) },
                onOpenDonate = { navigateAndClose(Routes.DONATE) },
                onOpenAccount = { navigateAndClose(Routes.ACCOUNT) },
            )
        },
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            NavHost(
                navController = navController,
                startDestination = Routes.CHAT_PATTERN,
                modifier = Modifier.fillMaxSize(),
            ) {
                // ── 聊天（默认页）──
                composable(
                    route = Routes.CHAT_PATTERN,
                    arguments = listOf(
                        navArgument(Routes.ARG_CONVERSATION_ID) {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                    ),
                ) { entry ->
                    val conversationId = entry.arguments?.getString(Routes.ARG_CONVERSATION_ID)
                    val vm: ChatViewModel = viewModel(
                        key = "chat-${conversationId ?: "new"}",
                        factory = ChatViewModel.factory(conversationId),
                    )
                    val chatState by vm.state.collectAsState()

                    // 路由 id 变化（点了抽屉里另一个会话）→ 让 VM 重新加载
                    LaunchedEffect(conversationId) {
                        if (!conversationId.isNullOrBlank()) vm.load(conversationId)
                    }

                    ChatScreen(
                        state = chatState,
                        onSend = vm::send,
                        onStop = vm::stop,
                        onRegenerate = vm::regenerate,
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onNewConversation = {
                            vm.newConversation()
                            gotoNewChat()
                        },
                    )
                }

                // ── 提示词列表 ──
                composable(Routes.PROMPTS) {
                    PromptListScreen(
                        onBack = { navController.popBackStack() },
                        onEdit = { id -> navController.navigate(Routes.promptEdit(id)) },
                    )
                }

                // ── 提示词编辑 ──
                composable(
                    route = Routes.PROMPT_EDIT_PATTERN,
                    arguments = listOf(
                        navArgument(Routes.ARG_TEMPLATE_ID) {
                            type = NavType.StringType
                            nullable = true
                            defaultValue = null
                        },
                    ),
                ) { entry ->
                    PromptEditScreen(
                        templateId = entry.arguments?.getString(Routes.ARG_TEMPLATE_ID),
                        onBack = { navController.popBackStack() },
                    )
                }

                composable(Routes.SETTINGS) {
                    SettingsScreen(onBack = { navController.popBackStack() })
                }

                composable(Routes.COMMUNITY) {
                    CommunityScreen(onBack = { navController.popBackStack() })
                }

                composable(Routes.DONATE) {
                    DonateScreen(onBack = { navController.popBackStack() })
                }

                composable(Routes.ACCOUNT) {
                    AccountScreen(onBack = { navController.popBackStack() })
                }
            }

            // 水印：最上层、铺满、不消费任何触摸事件
            WatermarkOverlay(
                enabled = settings.watermarkEnabled,
                text = "Awilern",
            )
        }
    }
}
