package com.hearwechat.message

/**
 * 消息存储（内存中的最近 N 条消息）
 * 用于群聊摘要、回复上下文等需要历史信息的场景
 */
class MessageStore(
    private val maxSize: Int = 50
) {
    private val messages = ArrayDeque<WeChatMessage>()

    @Synchronized
    fun add(msg: WeChatMessage) {
        while (messages.size >= maxSize) {
            messages.removeFirst()
        }
        messages.addLast(msg)
    }

    @Synchronized
    fun getRecent(count: Int): List<WeChatMessage> {
        return messages.takeLast(count)
    }

    @Synchronized
    fun getRecentJson(): String {
        val recent = getRecent(20)
        val json = recent.joinToString(",\n") { msg ->
            """{
                "sender": "${msg.sender}",
                "content": "${msg.content.replace("\"", "\\\"")}",
                "is_self": ${msg.isSelf},
                "type": "${msg.type.name.lowercase()}"
            }"""
        }
        return "[$json]"
    }

    @Synchronized
    fun clear() {
        messages.clear()
    }
}
