package com.hearwechat.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.app.Notification
import android.graphics.Path
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.hearwechat.message.MessageDedup
import com.hearwechat.message.MessageFormatter
import com.hearwechat.message.MessageType
import com.hearwechat.message.WeChatMessage
import com.hearwechat.ui.CaptureDebugStore
import com.hearwechat.vision.NormalizedRect
import com.hearwechat.vision.ScreenCaptureManager
import com.hearwechat.vision.SendUiTargets
import com.hearwechat.voice.TtsSpeaker
import java.util.Locale

class WeChatAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "WeChatService"
        private const val WECHAT_PACKAGE = "com.tencent.mm"
        private const val SEND_TEXT = "发送"
        private const val SEARCH_TEXT = "搜索"
        private const val FALLBACK_INPUT_VIEW_ID = "com.tencent.mm:id/b4s"
        private const val INSPECT_DEBOUNCE_MS = 250L

        private val NON_CHAT_TITLES = setOf("微信", "通讯录", "发现", "我")
        private val TAB_TEXTS = setOf("微信", "通讯录", "发现", "我")

        var instance: WeChatAccessibilityService? = null
            private set
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val messageDedup = MessageDedup()
    private lateinit var ttsSpeaker: TtsSpeaker

    private var currentWindowClass: String? = null
    private var lastWechatEventClass: String? = null
    private var lastMeaningfulWechatClass: String? = null
    private var lastWechatSource: AccessibilityNodeInfo? = null
    private var currentChatTitle: String? = null
    private var currentSingleChat = false
    private var currentLauncherList = false
    private var lastReadableText: String? = null
    private var lastReadableAtMs = 0L
    private var lastChatSignalAtMs = 0L
    private var lastDebugDumpAtMs = 0L
    private var lastVlmFallbackAtMs = 0L
    private var pendingReplyText: String? = null
    private var pendingReplyAttempts = 0

    private val inspectRunnable = Runnable {
        inspectCurrentWechatPage("debounced_content_change")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        ttsSpeaker = TtsSpeaker(this)
        Log.i(TAG, "onServiceConnected")

        serviceInfo = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPES_ALL_MASK
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            packageNames = arrayOf(WECHAT_PACKAGE)
            notificationTimeout = 120
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        Log.d(
            TAG,
            "onAccessibilityEvent type=${eventTypeToName(event.eventType)} class=${event.className} package=${event.packageName}"
        )

        if (event.packageName?.toString() != WECHAT_PACKAGE) {
            return
        }

        val className = event.className?.toString().orEmpty()
        if (className.isNotBlank()) {
            lastWechatEventClass = className
            if (isMeaningfulWechatClass(className)) {
                lastMeaningfulWechatClass = className
            }
            if (looksLikeChatSignalClass(className)) {
                lastChatSignalAtMs = System.currentTimeMillis()
            }
        }

        lastWechatSource?.recycle()
        lastWechatSource = event.source?.let { AccessibilityNodeInfo.obtain(it) }

        when (event.eventType) {
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> {
                handleWechatNotificationEvent(event)
            }

            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                currentWindowClass = if (shouldIgnoreLauncherTransition(className)) {
                    currentWindowClass
                } else {
                    className
                }
                Log.i(TAG, "Window changed class=$className")
                inspectCurrentWechatPage("window_state_changed")
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (currentWindowClass.isNullOrBlank() && className.isNotBlank()) {
                    currentWindowClass = className
                }
                scheduleInspect()
            }
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "onInterrupt")
        if (::ttsSpeaker.isInitialized) {
            ttsSpeaker.stop()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.w(TAG, "onDestroy")
        mainHandler.removeCallbacksAndMessages(null)
        instance = null
        lastMeaningfulWechatClass = null
        lastWechatSource?.recycle()
        lastWechatSource = null
        if (::ttsSpeaker.isInitialized) {
            ttsSpeaker.release()
        }
        messageDedup.clear()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Log.w(TAG, "onUnbind")
        instance = null
        lastMeaningfulWechatClass = null
        lastWechatSource?.recycle()
        lastWechatSource = null
        return super.onUnbind(intent)
    }

    fun generateReply(suggestion: String): Boolean {
        Log.i(
            TAG,
            "generateReply requested text=$suggestion currentWindowClass=${currentWindowClass ?: "unknown"} eventClass=${lastWechatEventClass ?: "unknown"} meaningfulClass=${lastMeaningfulWechatClass ?: "unknown"}"
        )
        pendingReplyText = suggestion
        pendingReplyAttempts = 0
        return trySendPendingReply("direct_request")
    }

    fun performGestureSend(text: String, targets: SendUiTargets): Boolean {
        Log.i(TAG, "performGestureSend targets=${targets.rawJson}")
        val stableInputRect = resolveStableInputRect(targets.inputBox)
        val stableSendRect = resolveStableSendRect(targets.sendButton)
        Log.i(TAG, "[SEND] stableInputRect=$stableInputRect stableSendRect=$stableSendRect")
        var sequenceStarted = false
        fun runSendFlow() {
            if (sequenceStarted) return
            sequenceStarted = true
            mainHandler.postDelayed({
                val textSetOk = trySetReplyTextOnly("gesture_input_focus", text)
                Log.i(TAG, "[SEND] text set after input tap=$textSetOk")
                if (textSetOk) {
                    mainHandler.postDelayed({
                        val sendOk = clickSendButtonWithFallback("after_set_text", stableSendRect)
                        Log.i(TAG, "[SEND] send button triggered after text set=$sendOk")
                        if (!sendOk) {
                            Log.w(TAG, "performGestureSend could not click send after text set, trying clipboard paste fallback")
                            tryPasteByGesture(text, stableInputRect, stableSendRect)
                        }
                    }, 450L)
                } else {
                    Log.w(TAG, "performGestureSend could not set text after input tap, trying clipboard paste fallback")
                    tryPasteByGesture(text, stableInputRect, stableSendRect)
                }
            }, 450L)
        }

        val tapped = dispatchTap(stableInputRect, "input_box") {
            runSendFlow()
        }
        if (tapped) {
            mainHandler.postDelayed({
                runSendFlow()
            }, 700L)
        }
        return tapped
    }

    private fun handleWechatNotificationEvent(event: AccessibilityEvent) {
        val readableText = buildReadableTextFromNotification(event)
        if (readableText.isBlank()) {
            Log.i(TAG, "Wechat notification received but readable text is empty")
            return
        }
        Log.i(TAG, "[MSG] notification readable text=$readableText")
        publishReadableMessage(readableText)
    }

    private fun buildReadableTextFromNotification(event: AccessibilityEvent): String {
        val notification = event.parcelableData as? Notification
        val extras = notification?.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val ticker = notification?.tickerText?.toString()?.trim().orEmpty()

        if (title.isNotBlank() && text.isNotBlank()) {
            return "$title 发来消息：$text"
        }
        if (ticker.isNotBlank()) {
            return ticker
        }

        val eventText = event.text
            ?.mapNotNull { it?.toString()?.trim() }
            ?.filter { it.isNotBlank() }
            .orEmpty()

        return when {
            eventText.size >= 2 -> "${eventText.first()} 发来消息：${eventText.last()}"
            eventText.size == 1 -> eventText.first()
            else -> ""
        }
    }

    private fun scheduleInspect() {
        mainHandler.removeCallbacks(inspectRunnable)
        mainHandler.postDelayed(inspectRunnable, INSPECT_DEBOUNCE_MS)
    }

    private fun inspectCurrentWechatPage(reason: String) {
        val activeRoot = rootInActiveWindow
        val root = when {
            activeRoot == null -> {
                lastWechatSource?.let { AccessibilityNodeInfo.obtain(it) }
            }
            activeRoot.packageName?.toString() == WECHAT_PACKAGE -> activeRoot
            else -> {
                activeRoot.recycle()
                lastWechatSource?.let { AccessibilityNodeInfo.obtain(it) }
            }
        } ?: run {
            Log.d(TAG, "inspect skipped because no wechat root is available reason=$reason")
            return
        }

        try {
            if (root.packageName?.toString() != WECHAT_PACKAGE) {
                Log.d(TAG, "inspect skipped because root package=${root.packageName} reason=$reason")
                return
            }

            val chatTitle = extractChatTitle(root)
            val visibleTexts = collectVisibleTextNodes(root)
            val singleChat = isSingleChatPage(root, chatTitle, visibleTexts)
            val launcherList = !singleChat && isLauncherListPage(root, visibleTexts)

            if (singleChat != currentSingleChat || chatTitle != currentChatTitle) {
                Log.i(
                    TAG,
                    "Single chat page=$singleChat title=${chatTitle ?: "unknown"} reason=$reason class=${currentWindowClass ?: "unknown"} eventClass=${lastMeaningfulWechatClass ?: lastWechatEventClass ?: "unknown"}"
                )
            }

            currentSingleChat = singleChat
            currentChatTitle = chatTitle
            currentLauncherList = launcherList

            when {
                singleChat -> {
                    handleSingleChatPage(root, chatTitle, visibleTexts)
                    trySendPendingReply("inspect_$reason")
                }
                launcherList -> handleLauncherListPage(visibleTexts)
                else -> CaptureDebugStore.lastMessage = "当前未处于微信单聊页"
            }
        } finally {
            root.recycle()
        }
    }

    private fun isSingleChatPage(
        root: AccessibilityNodeInfo,
        chatTitle: String?,
        visibleTexts: List<String>
    ): Boolean {
        val className = pickBestWechatClass()
        val normalizedTitle = chatTitle?.trim().orEmpty()
        val hasInput = hasMessageInputBox(root)
        val hasSend = hasSendButton(root)
        val hasRecyclerSignal = className.contains("RecyclerView", ignoreCase = true)
        val hasChatFrameSignal = className.contains("FrameLayout", ignoreCase = true) ||
            className.contains("LinearLayout", ignoreCase = true)
        val hasMessageTextSignal = visibleTexts.any { looksLikeMessageContent(it) }
        val keepChatSession = shouldKeepChatSession()

        if (normalizedTitle.isBlank()) {
            if (!(hasInput || hasSend || hasRecyclerSignal || (hasChatFrameSignal && hasMessageTextSignal) || keepChatSession)) {
                Log.d(TAG, "Single chat page=false reason=blank_title")
                return false
            }
            Log.d(
                TAG,
                "Single chat page title is blank, continue with structural signals class=$className hasInput=$hasInput hasSend=$hasSend hasMessageTextSignal=$hasMessageTextSignal keepChatSession=$keepChatSession"
            )
        }
        if (normalizedTitle.isNotBlank() && normalizedTitle in NON_CHAT_TITLES) {
            Log.d(TAG, "Single chat page=false reason=non_chat_title title=$normalizedTitle")
            return false
        }
        if (normalizedTitle.isNotBlank() && looksLikeGroupChatTitle(normalizedTitle)) {
            Log.d(TAG, "Single chat page=false reason=possible_group title=$normalizedTitle")
            return false
        }

        val looksLikeChat = hasInput || hasSend || hasRecyclerSignal || (hasChatFrameSignal && hasMessageTextSignal) || keepChatSession
        if (!looksLikeChat) {
            Log.d(TAG, "Single chat page=false reason=not_chat_window class=$className")
            return false
        }

        if (!hasInput && !hasSend && !hasRecyclerSignal && !hasMessageTextSignal) {
            Log.d(TAG, "Single chat page=false reason=no_message_signal class=$className")
            return false
        }

        return true
    }

    private fun isLauncherListPage(root: AccessibilityNodeInfo, visibleTexts: List<String>): Boolean {
        val className = currentWindowClass.orEmpty()
        if (!className.contains("LauncherUI", ignoreCase = true)) {
            return false
        }
        if (hasMessageInputBox(root) || hasSendButton(root)) {
            return false
        }
        return visibleTexts.any { it in TAB_TEXTS } && visibleTexts.any { looksLikeConversationName(it) }
    }

    private fun handleSingleChatPage(
        root: AccessibilityNodeInfo,
        chatTitle: String?,
        visibleTexts: List<String>
    ) {
        val latestMessage = extractLatestMessageFromNodes(root, chatTitle, visibleTexts)
        if (latestMessage == null) {
            Log.i(TAG, "[MSG] single chat latest message missing, VLM fallback can be used")
            dumpSingleChatDebug(root, "single_chat_no_latest_message")
            triggerVlmFallback("single_chat_no_latest_message")
            CaptureDebugStore.lastMessage = "已进入单聊，但暂未稳定提取到最新消息"
            return
        }

        if (latestMessage.isSelf) {
            Log.d(TAG, "Skip self latest message content=${latestMessage.content}")
            return
        }

        if (messageDedup.isDuplicate(latestMessage)) {
            Log.d(TAG, "Skip duplicate latest message content=${latestMessage.content}")
            return
        }

        messageDedup.add(latestMessage)
        publishReadableMessage(MessageFormatter.toSpeechText(latestMessage, chatTitle))
    }

    private fun handleLauncherListPage(visibleTexts: List<String>) {
        val latestUnread = extractLatestUnreadConversation(visibleTexts)
        if (latestUnread == null) {
            Log.d(TAG, "Launcher list detected but unread conversation not found")
            CaptureDebugStore.lastMessage = "当前位于微信消息列表页，暂未识别到明确未读消息"
            return
        }

        if (messageDedup.isDuplicate(latestUnread)) {
            Log.d(TAG, "Skip duplicate launcher unread content=${latestUnread.content}")
            return
        }

        messageDedup.add(latestUnread)
        publishReadableMessage(MessageFormatter.toSpeechText(latestUnread, latestUnread.sender))
    }

    private fun extractLatestMessageFromNodes(
        root: AccessibilityNodeInfo,
        chatTitle: String?,
        visibleTexts: List<String>
    ): WeChatMessage? {
        Log.i(TAG, "[MSG] single chat visible text node count=${visibleTexts.size}")
        if (visibleTexts.isNotEmpty()) {
            Log.d(TAG, "Visible text sample=${visibleTexts.take(12)}")
        }
        if (visibleTexts.isEmpty()) {
            dumpSingleChatDebug(root, "visible_text_empty")
            return null
        }

        val filtered = visibleTexts.filterNot { text ->
            text == SEND_TEXT ||
                text == SEARCH_TEXT ||
                text == chatTitle ||
                text in NON_CHAT_TITLES ||
                text in TAB_TEXTS ||
                looksLikeTimeText(text) ||
                text.length > 120
        }

        val latestContent = filtered.lastOrNull { looksLikeMessageContent(it) } ?: return null
        val type = detectMessageType(latestContent)
        val sender = inferSender(chatTitle, latestContent)
        Log.i(TAG, "Latest message from accessibility sender=$sender content=$latestContent")

        return WeChatMessage(
            sender = sender,
            content = latestContent,
            isSelf = sender == "我",
            type = type
        )
    }

    private fun extractLatestUnreadConversation(visibleTexts: List<String>): WeChatMessage? {
        Log.i(TAG, "[MSG] launcher visible text node count=${visibleTexts.size}")
        if (visibleTexts.isNotEmpty()) {
            Log.d(TAG, "Launcher visible text sample=${visibleTexts.take(12)}")
        }
        if (visibleTexts.isEmpty()) {
            return null
        }

        val filtered = visibleTexts.filterNot { text ->
            text.isBlank() ||
                text == SEARCH_TEXT ||
                text in NON_CHAT_TITLES ||
                text in TAB_TEXTS ||
                text.startsWith("微信(") ||
                looksLikeTimeText(text)
        }

        for (index in 0 until filtered.size - 1) {
            val sender = filtered[index]
            val preview = filtered[index + 1]
            if (!looksLikeConversationName(sender)) continue
            if (!looksLikeMessageContent(preview)) continue
            Log.i(TAG, "Launcher unread sender=$sender preview=$preview")
            return WeChatMessage(
                sender = sender,
                content = preview,
                isSelf = false,
                type = detectMessageType(preview)
            )
        }
        return null
    }

    private fun extractChatTitle(root: AccessibilityNodeInfo): String? {
        val visibleTexts = collectVisibleTextNodes(root)
        return visibleTexts.firstOrNull { candidate ->
            candidate.isNotBlank() &&
                candidate !in NON_CHAT_TITLES &&
                candidate !in TAB_TEXTS &&
                candidate != SEND_TEXT &&
                candidate != SEARCH_TEXT &&
                candidate.length <= 24 &&
                !looksLikeTimeText(candidate)
        }
    }

    private fun collectVisibleTextNodes(root: AccessibilityNodeInfo): List<String> {
        val result = linkedSetOf<String>()

        fun traverse(node: AccessibilityNodeInfo?) {
            if (node == null) return

            val text = node.text?.toString()?.trim().orEmpty()
            if (text.isNotBlank()) {
                result += text
            }

            val description = node.contentDescription?.toString()?.trim().orEmpty()
            if (description.isNotBlank() && description != text) {
                result += description
            }

            for (index in 0 until node.childCount) {
                traverse(node.getChild(index))
            }
        }

        traverse(root)

        if (result.isEmpty()) {
            lastWechatSource?.let { traverse(it) }
        }

        return result.toList()
    }

    private fun dumpSingleChatDebug(root: AccessibilityNodeInfo, reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastDebugDumpAtMs < 4_000L) {
            return
        }
        lastDebugDumpAtMs = now

        Log.w(
            TAG,
            "Single chat debug dump reason=$reason currentWindowClass=${currentWindowClass ?: "unknown"} lastEventClass=${lastWechatEventClass ?: "unknown"} lastMeaningfulClass=${lastMeaningfulWechatClass ?: "unknown"}"
        )
        Log.w(
            TAG,
            "Single chat debug root class=${root.className} package=${root.packageName} childCount=${root.childCount}"
        )

        val source = lastWechatSource
        if (source != null) {
            Log.w(
                TAG,
                "Single chat debug source class=${source.className} package=${source.packageName} childCount=${source.childCount}"
            )
        } else {
            Log.w(TAG, "Single chat debug source is null")
        }

        dumpNodeTree(root, "root", maxDepth = 4, maxChildren = 8)
        if (source != null && source !== root) {
            dumpNodeTree(source, "source", maxDepth = 4, maxChildren = 8)
        }
    }

    private fun triggerVlmFallback(reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastVlmFallbackAtMs < 8_000L) {
            Log.i(TAG, "Skip VLM fallback because a recent request already ran")
            return
        }
        lastVlmFallbackAtMs = now

        if (!ScreenCaptureManager.isProjectionReady()) {
            Log.i(TAG, "Skip VLM fallback because screen capture permission is not ready")
            return
        }

        Log.i(TAG, "[VLM] triggering fallback from accessibility reason=$reason")
        CaptureDebugStore.lastMessage = "无障碍未取到文本，正在尝试 VLM 识别并自动回复。"
        MediaProjectionForegroundService.requestAnalyzeAndReply(this, "收到")
    }

    private fun dispatchTap(
        rect: NormalizedRect,
        label: String,
        onDone: (() -> Unit)?
    ): Boolean {
        if (!rect.isValid()) {
            Log.w(TAG, "dispatchTap skipped for $label because rect is invalid")
            return false
        }

        val dm = resources.displayMetrics
        val x = rect.centerX() * dm.widthPixels
        val y = rect.centerY() * dm.heightPixels
        val path = Path().apply {
            moveTo(x, y)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
            .build()

        Log.i(TAG, "dispatchTap label=$label x=$x y=$y width=${dm.widthPixels} height=${dm.heightPixels}")
        return dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    Log.i(TAG, "dispatchTap completed label=$label")
                    onDone?.invoke()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    Log.w(TAG, "dispatchTap cancelled label=$label")
                }
            },
            null
        )
    }

    private fun tryPasteByGesture(
        text: String,
        inputRect: NormalizedRect,
        sendRect: NormalizedRect
    ) {
        setClipboardText(text)
        if (!inputRect.isValid()) {
            Log.w(TAG, "tryPasteByGesture skipped because input rect is invalid")
            return
        }

        dispatchLongPress(inputRect, "input_box_long_press") {
            mainHandler.postDelayed({
                val root = rootInActiveWindow
                if (root == null) {
                    Log.w(TAG, "tryPasteByGesture failed because root is null after long press")
                    return@postDelayed
                }
                try {
                    val pasteNodes = root.findAccessibilityNodeInfosByText("粘贴")
                    val pasteOk = pasteNodes.firstOrNull()?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
                    Log.i(TAG, "tryPasteByGesture pasteOk=$pasteOk pasteCandidates=${pasteNodes.size}")
                    if (pasteOk) {
                        mainHandler.postDelayed({
                            val sendOk = clickSendButtonWithFallback("after_paste", sendRect)
                            Log.i(TAG, "[SEND] send button triggered after paste=$sendOk")
                        }, 500L)
                    }
                } finally {
                    root.recycle()
                }
            }, 600L)
        }
    }

    private fun dispatchLongPress(
        rect: NormalizedRect,
        label: String,
        onDone: (() -> Unit)?
    ): Boolean {
        if (!rect.isValid()) {
            Log.w(TAG, "dispatchLongPress skipped for $label because rect is invalid")
            return false
        }

        val dm = resources.displayMetrics
        val x = rect.centerX() * dm.widthPixels
        val y = rect.centerY() * dm.heightPixels
        val path = Path().apply {
            moveTo(x, y)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 650))
            .build()

        Log.i(TAG, "dispatchLongPress label=$label x=$x y=$y")
        return dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    Log.i(TAG, "dispatchLongPress completed label=$label")
                    onDone?.invoke()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    Log.w(TAG, "dispatchLongPress cancelled label=$label")
                }
            },
            null
        )
    }

    private fun setClipboardText(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("hearwechat_reply", text))
        Log.i(TAG, "Clipboard updated for paste fallback")
    }

    private fun resolveStableInputRect(rect: NormalizedRect): NormalizedRect {
        if (rect.isValid() && !isSuspiciousInputRect(rect)) {
            return rect
        }
        val fallback = NormalizedRect(0.12f, 0.86f, 0.82f, 0.97f)
        Log.i(TAG, "[SEND] using stable fallback input rect=$fallback")
        return fallback
    }

    private fun resolveStableSendRect(rect: NormalizedRect): NormalizedRect {
        if (rect.isValid() && !isSuspiciousSendRect(rect)) {
            return rect
        }
        val fallback = NormalizedRect(0.84f, 0.86f, 0.98f, 0.97f)
        Log.i(TAG, "[SEND] using stable fallback send rect=$fallback")
        return fallback
    }

    private fun isSuspiciousInputRect(rect: NormalizedRect): Boolean {
        if (!rect.isValid()) return true
        val width = rect.x2 - rect.x1
        val height = rect.y2 - rect.y1
        return rect.y1 < 0.65f || width > 0.78f || height > 0.18f
    }

    private fun isSuspiciousSendRect(rect: NormalizedRect): Boolean {
        if (!rect.isValid()) return true
        val width = rect.x2 - rect.x1
        val height = rect.y2 - rect.y1
        return rect.y1 < 0.65f || width > 0.22f || height > 0.18f
    }

    private fun dumpNodeTree(
        node: AccessibilityNodeInfo?,
        label: String,
        depth: Int = 0,
        maxDepth: Int,
        maxChildren: Int
    ) {
        if (node == null || depth > maxDepth) return

        val indent = " ".repeat(depth * 2)
        val text = node.text?.toString()?.replace("\n", "\\n").orEmpty()
        val desc = node.contentDescription?.toString()?.replace("\n", "\\n").orEmpty()
        val viewId = node.viewIdResourceName.orEmpty()
        Log.w(
            TAG,
            "$label ${indent}depth=$depth class=${node.className} viewId=$viewId text=$text desc=$desc childCount=${node.childCount} editable=${node.isEditable} clickable=${node.isClickable} visible=${node.isVisibleToUser}"
        )

        val childLimit = minOf(node.childCount, maxChildren)
        for (index in 0 until childLimit) {
            dumpNodeTree(node.getChild(index), label, depth + 1, maxDepth, maxChildren)
        }
        if (node.childCount > childLimit) {
            Log.w(TAG, "$label ${indent}... truncated ${node.childCount - childLimit} children")
        }
    }

    private fun hasMessageInputBox(root: AccessibilityNodeInfo): Boolean {
        if (root.findAccessibilityNodeInfosByViewId(FALLBACK_INPUT_VIEW_ID).isNotEmpty()) {
            return true
        }
        return findEditableNode(root) != null
    }

    private fun hasSendButton(root: AccessibilityNodeInfo): Boolean {
        return root.findAccessibilityNodeInfosByText(SEND_TEXT).isNotEmpty()
    }

    private fun looksLikeMessageContent(text: String): Boolean {
        if (text.isBlank()) return false
        if (text in TAB_TEXTS || text in NON_CHAT_TITLES) return false
        if (text == SEND_TEXT || text == SEARCH_TEXT) return false
        if (looksLikeTimeText(text)) return false
        if (text.length == 1 && !text[0].isLetterOrDigit() && !isCjkChar(text[0])) return false
        return true
    }

    private fun looksLikeConversationName(text: String): Boolean {
        if (text.isBlank()) return false
        if (text in TAB_TEXTS || text in NON_CHAT_TITLES) return false
        if (looksLikeTimeText(text)) return false
        if (text.length > 24) return false
        return true
    }

    private fun isCjkChar(ch: Char): Boolean {
        val block = Character.UnicodeBlock.of(ch)
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
            block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_B ||
            block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS
    }

    private fun looksLikeTimeText(text: String): Boolean {
        return text.matches(Regex("^\\d{1,2}:\\d{2}$"))
    }

    private fun looksLikeGroupChatTitle(title: String): Boolean {
        return title.contains("(") ||
            title.contains("、") ||
            title.contains("群")
    }

    private fun detectMessageType(content: String): MessageType {
        val normalized = content.lowercase(Locale.ROOT)
        return when {
            normalized.contains("图片") || normalized.contains("[image]") -> MessageType.IMAGE
            normalized.contains("语音") || normalized.contains("[voice]") -> MessageType.VOICE
            normalized.contains("视频") || normalized.contains("[video]") -> MessageType.VIDEO
            normalized.contains("红包") -> MessageType.RED_PACKET
            normalized.contains("链接") || normalized.contains("http") -> MessageType.LINK
            else -> MessageType.TEXT
        }
    }

    private fun inferSender(chatTitle: String?, latestContent: String): String {
        if (latestContent.startsWith("我：") || latestContent.startsWith("我:")) {
            return "我"
        }
        return chatTitle ?: "对方"
    }

    private fun publishReadableMessage(text: String) {
        val now = System.currentTimeMillis()
        if (text == lastReadableText && now - lastReadableAtMs < 8_000L) {
            Log.i(TAG, "Skip duplicate readable message")
            return
        }
        lastReadableText = text
        lastReadableAtMs = now
        messageDedup.cleanExpired()
        CaptureDebugStore.lastMessage = text
        CaptureDebugStore.lastAnalysis = text
        Log.i(TAG, "[MSG] publish readable message=$text")
        ttsSpeaker.speak(text)
    }

    private fun trySetReplyTextOnly(reason: String, text: String): Boolean {
        val root = rootInActiveWindow
        val rootPackage = root?.packageName?.toString()
        Log.i(TAG, "[SEND] trySetReplyTextOnly reason=$reason rootPackage=${rootPackage ?: "null"}")
        if (root == null || rootPackage != WECHAT_PACKAGE) {
            root?.recycle()
            return false
        }
        return try {
            setTextOnly(root, text)
        } finally {
            root.recycle()
        }
    }

    private fun clickSendButtonWithFallback(reason: String, sendRect: NormalizedRect): Boolean {
        val root = rootInActiveWindow
        val rootPackage = root?.packageName?.toString()
        Log.i(TAG, "[SEND] clickSendButtonWithFallback reason=$reason rootPackage=${rootPackage ?: "null"}")
        if (root == null || rootPackage != WECHAT_PACKAGE) {
            root?.recycle()
            return false
        }
        return try {
            val sourceSnapshot = lastWechatSource?.let { AccessibilityNodeInfo.obtain(it) }
            try {
                val sendNode = findBestSendNode(root, sourceSnapshot)
                if (sendNode != null) {
                    val clickableNode = AccessibilityUtil.findClickableAncestor(sendNode) ?: sendNode
                    val sendOk = clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    Log.i(TAG, "[SEND] clickSendButtonWithFallback nodeClick=$sendOk")
                    if (sendOk) {
                        return true
                    }
                }
            } finally {
                sourceSnapshot?.recycle()
            }
            dispatchTap(sendRect, "send_button_fallback", null)
        } finally {
            root.recycle()
        }
    }

    private fun trySendPendingReply(reason: String): Boolean {
        val text = pendingReplyText ?: return false
        val root = rootInActiveWindow
        val rootPackage = root?.packageName?.toString()
        Log.i(
            TAG,
            "trySendPendingReply reason=$reason attempt=$pendingReplyAttempts rootPackage=${rootPackage ?: "null"}"
        )

        if (root == null || rootPackage != WECHAT_PACKAGE) {
            root?.recycle()
            bringWeChatToFront()
            schedulePendingReplyRetry("root_not_wechat")
            return false
        }

        try {
            val sent = pasteTextToInput(root, text)
            if (sent) {
                pendingReplyText = null
                pendingReplyAttempts = 0
                CaptureDebugStore.lastMessage = "已向当前微信聊天发送消息：$text"
                return true
            }
        } finally {
            root.recycle()
        }

        schedulePendingReplyRetry("send_failed")
        return false
    }

    private fun schedulePendingReplyRetry(reason: String) {
        if (pendingReplyText == null) return
        pendingReplyAttempts += 1
        if (pendingReplyAttempts > 6) {
            Log.w(TAG, "Pending reply giving up after attempts=$pendingReplyAttempts reason=$reason")
            CaptureDebugStore.lastMessage = "发送测试消息失败：未能回到微信单聊页或未找到输入框/发送按钮。"
            pendingReplyText = null
            pendingReplyAttempts = 0
            return
        }
        Log.i(TAG, "Scheduling pending reply retry attempt=$pendingReplyAttempts reason=$reason")
        mainHandler.postDelayed(
            { trySendPendingReply("retry_$reason") },
            600L
        )
    }

    private fun bringWeChatToFront() {
        val launchIntent = packageManager.getLaunchIntentForPackage(WECHAT_PACKAGE)
        if (launchIntent == null) {
            Log.w(TAG, "bringWeChatToFront failed because launch intent is null")
            return
        }
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        try {
            startActivity(launchIntent)
            Log.i(TAG, "bringWeChatToFront launched WeChat")
        } catch (t: Throwable) {
            Log.e(TAG, "bringWeChatToFront failed", t)
        }
    }

    private fun pickBestWechatClass(): String {
        return when {
            !lastMeaningfulWechatClass.isNullOrBlank() -> lastMeaningfulWechatClass!!
            !lastWechatEventClass.isNullOrBlank() -> lastWechatEventClass!!
            !currentWindowClass.isNullOrBlank() -> currentWindowClass!!
            else -> ""
        }
    }

    private fun shouldIgnoreLauncherTransition(className: String): Boolean {
        if (!className.contains("LauncherUI", ignoreCase = true)) {
            return false
        }
        return shouldKeepChatSession()
    }

    private fun shouldKeepChatSession(): Boolean {
        val now = System.currentTimeMillis()
        val recentChatSignal = now - lastChatSignalAtMs < 4_000L
        val recentClass = pickBestWechatClass()
        return recentChatSignal && (
            recentClass.contains("ChattingMainUI", ignoreCase = true) ||
                recentClass.contains("ChattingUI", ignoreCase = true) ||
                recentClass.contains("RecyclerView", ignoreCase = true) ||
                recentClass.contains("FrameLayout", ignoreCase = true)
            )
    }

    private fun looksLikeChatSignalClass(className: String): Boolean {
        return className.contains("ChattingMainUI", ignoreCase = true) ||
            className.contains("ChattingUI", ignoreCase = true) ||
            className.contains("RecyclerView", ignoreCase = true) ||
            className.contains("FrameLayout", ignoreCase = true)
    }

    private fun isMeaningfulWechatClass(className: String): Boolean {
        return className.contains("ChattingUI", ignoreCase = true) ||
            className.contains("LauncherUI", ignoreCase = true) ||
            className.contains("RecyclerView", ignoreCase = true) ||
            className.contains("FrameLayout", ignoreCase = true) ||
            className.contains("LinearLayout", ignoreCase = true)
    }

    private fun pasteTextToInput(root: AccessibilityNodeInfo, text: String): Boolean {
        Log.i(
            TAG,
            "pasteTextToInput root package=${root.packageName} class=${root.className} childCount=${root.childCount}"
        )

        val setTextOk = setTextOnly(root, text)
        if (!setTextOk) {
            Log.i(TAG, "generateReply setTextOk=false sendOk=false text=$text")
            return false
        }

        val sourceSnapshot = lastWechatSource?.let { AccessibilityNodeInfo.obtain(it) }
        try {
            val sendNode = findBestSendNode(root, sourceSnapshot)
            val sendOk = sendNode?.let { candidate ->
                val clickableNode = AccessibilityUtil.findClickableAncestor(candidate) ?: candidate
                Log.i(
                    TAG,
                    "pasteTextToInput sendNode class=${clickableNode.className} viewId=${clickableNode.viewIdResourceName} text=${clickableNode.text} clickable=${clickableNode.isClickable} visible=${clickableNode.isVisibleToUser}"
                )
                clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } ?: false

            Log.i(TAG, "generateReply setTextOk=$setTextOk sendOk=$sendOk text=$text")
            return setTextOk && sendOk
        } finally {
            sourceSnapshot?.recycle()
        }
    }

    private fun setTextOnly(root: AccessibilityNodeInfo, text: String): Boolean {
        val sourceSnapshot = lastWechatSource?.let { AccessibilityNodeInfo.obtain(it) }
        try {
            val inputNode = findBestInputNode(root, sourceSnapshot) ?: return false
            Log.i(
                TAG,
                "setTextOnly inputNode class=${inputNode.className} viewId=${inputNode.viewIdResourceName} text=${inputNode.text} desc=${inputNode.contentDescription}"
            )

            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    text
                )
            }
            val setTextOk = inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            Log.i(TAG, "setTextOnly setTextOk=$setTextOk text=$text")
            return setTextOk
        } finally {
            sourceSnapshot?.recycle()
        }
    }

    private fun findEditableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val result = AccessibilityUtil.findFirstEditable(root)
        if (result == null) {
            Log.w(TAG, "findEditableNode failed to locate editable input in current root")
            dumpSingleChatDebug(root, "find_editable_failed")
        } else {
            Log.i(
                TAG,
                "findEditableNode hit editable class=${result.className} viewId=${result.viewIdResourceName} text=${result.text}"
            )
        }
        return result
    }

    private fun findBestInputNode(
        root: AccessibilityNodeInfo,
        source: AccessibilityNodeInfo?
    ): AccessibilityNodeInfo? {
        val candidates = listOf(root, source)
        for (candidateRoot in candidates) {
            val editable = candidateRoot?.let { AccessibilityUtil.findFirstEditable(it) }
            if (editable != null) return editable

            val byViewId = candidateRoot?.let { AccessibilityUtil.findFirstByViewId(it, FALLBACK_INPUT_VIEW_ID) }
            if (byViewId != null) {
                Log.i(TAG, "findBestInputNode matched fallback viewId=$FALLBACK_INPUT_VIEW_ID")
                return byViewId
            }

            val byClass = candidateRoot?.let { AccessibilityUtil.findFirstByClassName(it, "android.widget.EditText") }
            if (byClass != null) {
                Log.i(TAG, "findBestInputNode matched android.widget.EditText")
                return byClass
            }
        }
        Log.w(TAG, "findBestInputNode failed on both root and source")
        dumpSingleChatDebug(root, "find_best_input_failed")
        return null
    }

    private fun findBestSendNode(
        root: AccessibilityNodeInfo,
        source: AccessibilityNodeInfo?
    ): AccessibilityNodeInfo? {
        val candidates = listOf(root, source)
        for (candidateRoot in candidates) {
            val byText = candidateRoot?.let { AccessibilityUtil.findFirstByText(it, SEND_TEXT) }
            if (byText != null) {
                Log.i(TAG, "findBestSendNode matched text=$SEND_TEXT")
                return byText
            }
        }
        Log.i(TAG, "findBestSendNode did not find send button yet")
        return null
    }

    private fun eventTypeToName(type: Int): String {
        return when (type) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> "TYPE_VIEW_CLICKED"
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> "TYPE_VIEW_LONG_CLICKED"
            AccessibilityEvent.TYPE_VIEW_SELECTED -> "TYPE_VIEW_SELECTED"
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> "TYPE_VIEW_FOCUSED"
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> "TYPE_VIEW_TEXT_CHANGED"
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "TYPE_WINDOW_STATE_CHANGED"
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> "TYPE_NOTIFICATION_STATE_CHANGED"
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> "TYPE_WINDOW_CONTENT_CHANGED"
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> "TYPE_VIEW_SCROLLED"
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> "TYPE_WINDOWS_CHANGED"
            else -> "TYPE_$type"
        }
    }
}
