package com.hearwechat.message

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.hearwechat.service.WeChatAccessibilityService

/**
 * 消息解析器
 * 从 AccessibilityEvent 中提取微信消息的结构化信息
 */
data class WeChatMessage(
    val sender: String,
    val content: String,
    val isSelf: Boolean,
    val type: MessageType,
    val timestamp: Long = System.currentTimeMillis()
)

enum class MessageType {
    TEXT, IMAGE, VOICE, VIDEO, RED_PACKET, LINK, UNKNOWN
}

class MessageParser {

    /**
     * 从 AccessibilityEvent 解析微信消息
     */
    fun parse(event: AccessibilityEvent): WeChatMessage? {
        val service = WeChatAccessibilityService.instance ?: return null
        val root = service.rootInActiveWindow ?: return null

        try {
            val text = event.text?.joinToString("")?.trim()
            if (text.isNullOrEmpty()) return null

            // 尝试从界面中提取发送者信息
            val sender = extractSender(root) ?: "未知"
            val isSelf = extractIsSelf(root)
            val type = detectMessageType(root, text)

            return WeChatMessage(
                sender = sender,
                content = text,
                isSelf = isSelf,
                type = type
            )
        } finally {
            root.recycle()
        }
    }

    /**
     * 从聊天界面提取发送者昵称
     */
    private fun extractSender(root: AccessibilityNodeInfo): String? {
        // 微信消息气泡上方的昵称节点
        val possibleSenderIds = listOf(
            "com.tencent.mm:id/b6k", // 消息发送者昵称
            "com.tencent.mm:id/b4h",
        )

        for (id in possibleSenderIds) {
            val nodes = root.findAccessibilityNodeInfosByViewId(id)
            if (nodes.isNotEmpty()) {
                val text = nodes.firstOrNull()?.text?.toString()?.trim()
                if (!text.isNullOrEmpty()) return text
            }
        }
        return null
    }

    /**
     * 判断消息是否是自己发送的
     */
    private fun extractIsSelf(root: AccessibilityNodeInfo): Boolean {
        // 微信中自己发的消息在右侧，对方发的在左侧
        // 通过查找特定 layout 标识来判断
        val rightAlignNodes = root.findAccessibilityNodeInfosByViewId(
            "com.tencent.mm:id/aud" // 右侧布局
        )
        return rightAlignNodes.isNotEmpty()
    }

    /**
     * 检测消息类型
     */
    private fun detectMessageType(
        root: AccessibilityNodeInfo,
        content: String
    ): MessageType {
        // 通过内容特征判断消息类型
        return when {
            content.contains("[图片]", ignoreCase = true) ||
                    content.contains("[Image]", ignoreCase = true) -> MessageType.IMAGE
            content.contains("[语音]", ignoreCase = true) ||
                    content.contains("[Voice]", ignoreCase = true) -> MessageType.VOICE
            content.contains("[视频]", ignoreCase = true) ||
                    content.contains("[Video]", ignoreCase = true) -> MessageType.VIDEO
            content.contains("[微信红包]", ignoreCase = true) ||
                    content.contains("[红包]", ignoreCase = true) -> MessageType.RED_PACKET
            content.contains("[链接]", ignoreCase = true) ||
                    content.contains("[Link]", ignoreCase = true) -> MessageType.LINK
            else -> MessageType.TEXT
        }
    }
}
