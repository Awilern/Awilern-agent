package com.awilern.chat.ui

/**
 * 全局路由表（对应 CONTRACT.md 13.1）。
 *
 * 设计意图：路由名是字符串，散落在各页面里最容易写错；
 * 统一收在这里，配合 [chat] 之类的构造函数，任何跳转都不用拼字符串。
 */
object Routes {
    /** 聊天页。默认页；可带 ?conversationId=xxx 打开指定会话 */
    const val CHAT = "chat"
    const val PROMPTS = "prompts"
    const val PROMPT_EDIT = "prompt_edit?templateId={templateId}"
    const val SETTINGS = "settings"
    const val COMMUNITY = "community"
    const val DONATE = "donate"
    const val ACCOUNT = "account"

    /** 聊天页的可选参数名 */
    const val ARG_CONVERSATION_ID = "conversationId"

    /** 提示词编辑页的参数名 */
    const val ARG_TEMPLATE_ID = "templateId"

    /**
     * NavHost 里真正注册的聊天路由模式。
     * 用可选查询参数而不是两个路由，是为了「新建对话」和「打开旧对话」共用同一个目的地，
     * 避免聊天页在返回栈里堆出两层。
     */
    const val CHAT_PATTERN = "$CHAT?$ARG_CONVERSATION_ID={$ARG_CONVERSATION_ID}"

    /** 跳到聊天页；[id] 为空表示新对话 */
    fun chat(id: String? = null): String =
        if (id.isNullOrBlank()) CHAT else "$CHAT?$ARG_CONVERSATION_ID=$id"

    /** 跳到提示词编辑页；[templateId] 为空表示新建 */
    fun promptEdit(templateId: String? = null): String =
        if (templateId.isNullOrBlank()) "prompt_edit" else "prompt_edit?$ARG_TEMPLATE_ID=$templateId"

    /** 提示词编辑页实际注册的路由模式（参数可缺省） */
    const val PROMPT_EDIT_PATTERN = "prompt_edit?$ARG_TEMPLATE_ID={$ARG_TEMPLATE_ID}"
}
