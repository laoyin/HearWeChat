package com.hearwechat.message

import android.util.LruCache

/**
 * 消息去重器
 * 使用 LRU 缓存 + 内容 MD5 避免重复播报同一条消息
 */
class MessageDedup(
    private val maxCacheSize: Int = 100
) {
    private val cache = LruCache<String, Long>(maxCacheSize)

    /**
     * 判断是否为重复消息
     */
    fun isDuplicate(msg: WeChatMessage): Boolean {
        val key = hashMessage(msg)
        return cache.get(key) != null
    }

    /**
     * 添加消息到去重缓存
     */
    fun add(msg: WeChatMessage) {
        val key = hashMessage(msg)
        cache.put(key, msg.timestamp)
    }

    /**
     * 清除所有缓存
     */
    fun clear() {
        cache.evictAll()
    }

    /**
     * 生成消息唯一标识
     * 使用 发送者 + 内容 组合，避免时间戳影响去重判断
     */
    private fun hashMessage(msg: WeChatMessage): String {
        val raw = "${msg.sender}|${msg.content}|${msg.type}"
        return raw.hashCode().toString()
    }

    /**
     * 清除超过 N 秒的旧缓存（防止内存泄漏）
     */
    fun cleanExpired(maxAgeMs: Long = 300_000) {
        val now = System.currentTimeMillis()
        val keysToRemove = mutableListOf<String>()
        for ((key, timestamp) in cache.snapshot()) {
            if (now - timestamp > maxAgeMs) {
                keysToRemove.add(key)
            }
        }
        keysToRemove.forEach { cache.remove(it) }
    }
}
