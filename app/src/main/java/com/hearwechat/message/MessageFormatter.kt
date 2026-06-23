package com.hearwechat.message

object MessageFormatter {

    fun toSpeechText(message: WeChatMessage, chatTitle: String?): String {
        val sender = when {
            message.sender.isBlank() -> chatTitle ?: "对方"
            message.sender == "我" -> "我"
            else -> message.sender
        }

        return when (message.type) {
            MessageType.TEXT -> "$sender 发来消息：${message.content}"
            MessageType.IMAGE -> "$sender 发来一张图片"
            MessageType.VOICE -> "$sender 发来一条语音消息"
            MessageType.VIDEO -> "$sender 发来一条视频消息"
            MessageType.RED_PACKET -> "$sender 发来一个红包"
            MessageType.LINK -> "$sender 发来一条链接消息"
            MessageType.UNKNOWN -> "$sender 发来一条消息"
        }
    }
}
