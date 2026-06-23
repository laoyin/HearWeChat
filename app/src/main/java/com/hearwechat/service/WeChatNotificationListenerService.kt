package com.hearwechat.service

import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.hearwechat.ui.CaptureDebugStore
import com.hearwechat.voice.TtsSpeaker

class WeChatNotificationListenerService : NotificationListenerService() {

    companion object {
        private const val TAG = "WeChatNotifySvc"
        private const val WECHAT_PACKAGE = "com.tencent.mm"

        fun isEnabled(context: android.content.Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ).orEmpty()
            val component = ComponentName(
                context,
                WeChatNotificationListenerService::class.java
            ).flattenToString()
            return enabled.contains(component, ignoreCase = true)
        }
    }

    private var ttsSpeaker: TtsSpeaker? = null
    private var lastReadableText: String? = null
    private var lastReadableAtMs = 0L

    override fun onCreate() {
        super.onCreate()
        ttsSpeaker = TtsSpeaker(this)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.i(TAG, "onListenerConnected")
        CaptureDebugStore.lastMessage = "通知监听已连接，可在后台读取微信新消息。"
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        Log.w(TAG, "onListenerDisconnected")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        if (sbn.packageName != WECHAT_PACKAGE) {
            return
        }

        val readable = buildReadableText(sbn)
        if (readable.isBlank()) {
            Log.i(TAG, "WeChat notification posted but readable text is empty")
            return
        }

        if (shouldSkipDuplicate(readable)) {
            Log.i(TAG, "Skip duplicate notification readable text")
            return
        }

        Log.i(TAG, "WeChat notification readable text=$readable")
        CaptureDebugStore.lastMessage = readable
        CaptureDebugStore.lastAnalysis = readable
        ttsSpeaker?.speak(readable)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
    }

    override fun onDestroy() {
        super.onDestroy()
        ttsSpeaker?.release()
        ttsSpeaker = null
    }

    private fun buildReadableText(sbn: StatusBarNotification): String {
        val notification = sbn.notification
        val extras = notification.extras
        val title = extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)
            ?.toString()
            ?.trim()
            .orEmpty()
        val text = extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)
            ?.toString()
            ?.trim()
            .orEmpty()
        val subText = extras?.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT)
            ?.toString()
            ?.trim()
            .orEmpty()
        val ticker = notification.tickerText?.toString()?.trim().orEmpty()

        return when {
            title.isNotBlank() && text.isNotBlank() -> "$title 发来消息：$text"
            title.isNotBlank() && subText.isNotBlank() -> "$title 发来消息：$subText"
            ticker.isNotBlank() -> ticker
            else -> {
                val allText = extras?.keySet()
                    ?.mapNotNull { key -> extras.get(key)?.toString()?.trim() }
                    ?.filter { it.isNotBlank() }
                    .orEmpty()
                allText.joinToString(" ").trim()
            }
        }
    }

    private fun shouldSkipDuplicate(text: String): Boolean {
        val now = System.currentTimeMillis()
        if (text == lastReadableText && now - lastReadableAtMs < 8_000L) {
            return true
        }
        lastReadableText = text
        lastReadableAtMs = now
        return false
    }
}
