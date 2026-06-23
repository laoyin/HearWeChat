package com.hearwechat.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.graphics.BitmapFactory
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.hearwechat.R
import com.hearwechat.engine.MnnEngine
import com.hearwechat.ui.CaptureDebugStore
import com.hearwechat.ui.MainActivity
import com.hearwechat.vision.SendUiTargets
import com.hearwechat.vision.ScreenCaptureManager
import com.hearwechat.vision.VlmAnalyzer
import com.hearwechat.vision.VlmResult
import org.json.JSONObject
import java.io.File

class MediaProjectionForegroundService : Service() {

    companion object {
        private const val TAG = "MediaProjSvc"
        private const val CHANNEL_ID = "screen_capture_channel"
        private const val NOTIFICATION_ID = 1002
        private const val ACTION_START = "com.hearwechat.action.START_MEDIA_PROJECTION"
        private const val ACTION_STOP = "com.hearwechat.action.STOP_MEDIA_PROJECTION"
        private const val ACTION_DELAYED_ANALYZE = "com.hearwechat.action.DELAYED_ANALYZE"
        private const val ACTION_SEND_TEXT = "com.hearwechat.action.SEND_TEXT"
        private const val ACTION_ANALYZE_AND_REPLY = "com.hearwechat.action.ANALYZE_AND_REPLY"
        private const val ACTION_DEBUG_OCR_LATEST = "com.hearwechat.action.DEBUG_OCR_LATEST"
        private const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val EXTRA_RESULT_DATA = "extra_result_data"
        private const val EXTRA_DELAY_MS = "extra_delay_ms"
        private const val EXTRA_SEND_TEXT = "extra_send_text"

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, MediaProjectionForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun scheduleDelayedAnalyze(context: Context, delayMs: Long) {
            val intent = Intent(context, MediaProjectionForegroundService::class.java).apply {
                action = ACTION_DELAYED_ANALYZE
                putExtra(EXTRA_DELAY_MS, delayMs)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun analyzeNow(context: Context) {
            scheduleDelayedAnalyze(context, 0L)
        }

        fun requestSendText(context: Context, text: String) {
            Log.i(TAG, "requestSendText called text=$text")
            val intent = Intent(context, MediaProjectionForegroundService::class.java).apply {
                action = ACTION_SEND_TEXT
                putExtra(EXTRA_SEND_TEXT, text)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun requestAnalyzeAndReply(context: Context, text: String) {
            Log.i(TAG, "[SEND] requestAnalyzeAndReply called text=$text")
            val intent = Intent(context, MediaProjectionForegroundService::class.java).apply {
                action = ACTION_ANALYZE_AND_REPLY
                putExtra(EXTRA_SEND_TEXT, text)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun requestDebugOcrLatest(context: Context) {
            Log.i(TAG, "[VLM] requestDebugOcrLatest called")
            val intent = Intent(context, MediaProjectionForegroundService::class.java).apply {
                action = ACTION_DEBUG_OCR_LATEST
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, MediaProjectionForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var screenCaptureManager: ScreenCaptureManager
    private lateinit var mnnEngine: MnnEngine
    private var vlmAnalyzer: VlmAnalyzer? = null
    private var pendingAnalyzeDelayMs: Long? = null
    @Volatile
    private var analyzeAndReplyRunning = false

    override fun onCreate() {
        super.onCreate()
        screenCaptureManager = ScreenCaptureManager(this)
        mnnEngine = MnnEngine(this)
        Thread {
            val loaded = mnnEngine.loadModelBundle("qwen3-vl-mnn")
            if (loaded) {
                vlmAnalyzer = VlmAnalyzer(mnnEngine)
                CaptureDebugStore.nativeReady = true
                CaptureDebugStore.vlmReady = true
                updateStatus("服务侧 VLM 已就绪，等待截图任务。")
                val pendingDelay = pendingAnalyzeDelayMs
                if (pendingDelay != null) {
                    pendingAnalyzeDelayMs = null
                    Log.i(TAG, "Running pending delayed analyze after VLM became ready")
                    scheduleCaptureAndAnalyze(pendingDelay)
                }
            } else {
                CaptureDebugStore.nativeReady = false
                CaptureDebugStore.vlmReady = false
                updateStatus("服务侧 VLM 尚未就绪，请检查模型目录和 JNI 加载。")
            }
        }.start()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            Log.i(TAG, "onStartCommand action=${intent?.action} startId=$startId")
            when (intent?.action) {
                ACTION_STOP -> {
                    Log.i(TAG, "Stopping media projection foreground service")
                    ScreenCaptureManager.stopSharedProjection()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }

                ACTION_START -> {
                    Log.i(TAG, "Starting media projection foreground service")
                    startProjection(intent)
                }

                ACTION_DELAYED_ANALYZE -> {
                    val delayMs = intent.getLongExtra(EXTRA_DELAY_MS, 5000L)
                    Log.i(TAG, "Scheduling delayed analyze delayMs=$delayMs")
                    ensureForegroundForFollowUpWork("截图分析任务已提交，等待执行。")
                    scheduleCaptureAndAnalyze(delayMs)
                }

                ACTION_SEND_TEXT -> {
                    val text = intent.getStringExtra(EXTRA_SEND_TEXT).orEmpty()
                    Log.i(TAG, "Scheduling send text request text=$text")
                    ensureForegroundForFollowUpWork("发送任务已提交，等待执行。")
                    scheduleSendText(text)
                }

                ACTION_ANALYZE_AND_REPLY -> {
                    val text = intent.getStringExtra(EXTRA_SEND_TEXT).orEmpty()
                    Log.i(TAG, "Scheduling analyze-and-reply request text=$text")
                    ensureForegroundForFollowUpWork("识别并回复任务已提交，等待执行。")
                    scheduleAnalyzeAndReply(text)
                }

                ACTION_DEBUG_OCR_LATEST -> {
                    Log.i(TAG, "Scheduling debug OCR latest cached image request")
                    ensureForegroundForFollowUpWork("OCR 调试任务已提交，等待执行。")
                    scheduleDebugOcrLatest()
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "onStartCommand crashed", t)
            updateStatus("发送服务异常：${t.javaClass.simpleName}")
        }
        return START_STICKY
    }

    private fun startProjection(intent: Intent) {
        startForegroundCompat(buildNotification("屏幕截图服务运行中", "已获得截图授权，等待触发截图分析"))

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            Log.e(TAG, "Invalid projection start args resultCode=$resultCode dataNull=${resultData == null}")
            updateStatus("截图授权结果无效，前台服务无法初始化 MediaProjection。")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = manager.getMediaProjection(resultCode, resultData)
            projection?.registerCallback(object : android.media.projection.MediaProjection.Callback() {
                override fun onStop() {
                    Log.w(TAG, "MediaProjection callback onStop from service")
                    ScreenCaptureManager.clearSharedProjection()
                    updateStatus("MediaProjection 已停止，请重新授权截图。")
                }
            }, mainHandler)
            ScreenCaptureManager.setSharedProjection(projection)
            Log.i(TAG, "MediaProjection initialized. projectionNull=${projection == null}")

            if (projection == null) {
                updateStatus("MediaProjection 初始化失败，返回了空对象。")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            } else {
                updateStatus("截图授权已完成，可以开始共享页面分析。")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start MediaProjection in foreground service", t)
            ScreenCaptureManager.clearSharedProjection()
            updateStatus("前台服务初始化 MediaProjection 失败：${t.javaClass.simpleName}")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun scheduleCaptureAndAnalyze(delayMs: Long) {
        if (!ScreenCaptureManager.isProjectionReady()) {
            updateStatus("截图权限未就绪，无法安排延时分析。")
            return
        }
        if (vlmAnalyzer == null || !mnnEngine.isReady()) {
            pendingAnalyzeDelayMs = delayMs
            updateStatus("VLM 尚未就绪，已记录请求，模型就绪后会自动执行延时分析。")
            return
        }

        if (delayMs <= 0L) {
            updateStatus("前台服务准备立即截图分析，请保持微信聊天页停留。")
        } else {
            updateStatus("前台服务将在 ${delayMs / 1000} 秒后截图分析，请切到共享页面并停留。")
        }
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.postDelayed({
            Log.i(TAG, "Foreground service delayed analyze fired")
            performCaptureAndAnalyze()
        }, delayMs)
    }

    private fun performCaptureAndAnalyze() {
        val analyzer = vlmAnalyzer
        if (analyzer == null || !mnnEngine.isReady()) {
            updateStatus("延时任务触发时 VLM 仍未就绪。")
            return
        }

        updateStatus("延时任务已触发，开始执行截图。")
        Log.i(TAG, "performCaptureAndAnalyze begin")

        try {
            screenCaptureManager.capture { bitmap ->
                Log.i(TAG, "capture callback returned bitmapNull=${bitmap == null}")
                if (bitmap == null) {
                    updateAnalysisResult("服务侧截图失败，请确认共享页面仍在前台。", "本次未返回结果")
                    return@capture
                }

                val roi = screenCaptureManager.clipChatArea(bitmap)
                Log.i(TAG, "ROI prepared width=${roi.width} height=${roi.height}")
                updateStatus("服务侧截图成功，正在执行 VLM 识别。")
                analyzer.analyze(roi) { result ->
                    Log.i(TAG, "analyze callback returned resultNull=${result == null}")
                    if (result == null) {
                        updateAnalysisResult("服务侧 VLM 分析失败，请查看日志。", "本次未返回结果")
                    } else {
                        updateAnalysisResult(result.message, result.extractedText, result.rawJson)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "performCaptureAndAnalyze failed before capture callback", t)
            updateAnalysisResult(
                "服务侧截图流程异常：${t.javaClass.simpleName}",
                "本次未返回结果"
            )
        }
    }

    private fun scheduleSendText(text: String) {
        Log.i(TAG, "scheduleSendText entered text=$text projectionReady=${ScreenCaptureManager.isProjectionReady()} vlmReady=${vlmAnalyzer != null} engineReady=${mnnEngine.isReady()}")
        if (text.isBlank()) {
            updateStatus("发送文本为空，已忽略。")
            return
        }
        if (!ScreenCaptureManager.isProjectionReady()) {
            updateStatus("截图权限未就绪，无法执行 VLM 发送。")
            return
        }
        if (vlmAnalyzer == null || !mnnEngine.isReady()) {
            updateStatus("VLM 尚未就绪，暂时无法执行 VLM 发送。")
            return
        }
        performCaptureLocateAndSend(text)
    }

    private fun scheduleAnalyzeAndReply(text: String) {
        Log.i(TAG, "[SEND] scheduleAnalyzeAndReply text=$text projectionReady=${ScreenCaptureManager.isProjectionReady()} vlmReady=${vlmAnalyzer != null} engineReady=${mnnEngine.isReady()}")
        if (text.isBlank()) {
            updateStatus("自动回复文本为空，已忽略。")
            return
        }
        if (!ScreenCaptureManager.isProjectionReady()) {
            updateStatus("截图权限未就绪，无法执行识别并回复。")
            return
        }
        if (vlmAnalyzer == null || !mnnEngine.isReady()) {
            updateStatus("VLM 尚未就绪，暂时无法执行识别并回复。")
            return
        }
        if (analyzeAndReplyRunning) {
            Log.i(TAG, "[SEND] analyze-and-reply ignored because another run is still active")
            updateStatus("上一条识别并回复任务仍在执行，已忽略本次重复请求。")
            return
        }
        analyzeAndReplyRunning = true
        performCaptureAnalyzeAndReply(text)
    }

    private fun scheduleDebugOcrLatest() {
        val analyzer = vlmAnalyzer
        if (analyzer == null || !mnnEngine.isReady()) {
            updateStatus("VLM 尚未就绪，无法执行 OCR 调试。")
            return
        }
        val latest = cacheDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("vlm_input_") && it.extension.equals("jpg", ignoreCase = true) }
            ?.maxByOrNull { it.lastModified() }

        if (latest == null) {
            updateStatus("缓存目录里没有可用的 vlm_input_*.jpg 调试图片。")
            return
        }

        val bitmap = BitmapFactory.decodeFile(latest.absolutePath)
        if (bitmap == null) {
            updateStatus("最新调试图片解码失败：${latest.name}")
            return
        }

        Log.i(TAG, "[VLM] debug OCR latest file=${latest.absolutePath}")
        updateStatus("正在对最新缓存图执行手机端 OCR 调试。")
        analyzer.analyzeVisibleText(bitmap) { result ->
            if (result == null) {
                updateAnalysisResult("OCR 调试失败，请查看日志。", "本次未返回结果")
            } else {
                updateAnalysisResult(result.message, result.extractedText, result.rawJson)
            }
            bitmap.recycle()
        }
    }

    private fun performCaptureLocateAndSend(text: String) {
        val analyzer = vlmAnalyzer ?: run {
            updateStatus("VLM 尚未就绪，无法定位发送控件。")
            return
        }

        updateStatus("正在截图并定位输入框与发送按钮。")
        try {
            screenCaptureManager.capture { bitmap ->
                try {
                    if (bitmap == null) {
                        updateStatus("发送流程截图失败，请确认微信聊天页仍在前台。")
                        return@capture
                    }

                    analyzer.analyzeSendTargets(bitmap) { targets ->
                        try {
                            if (targets == null) {
                                updateStatus("VLM 未返回可用的发送控件定位结果。")
                                return@analyzeSendTargets
                            }

                            Log.i(TAG, "Send target result=${targets.rawJson}")
                            val service = WeChatAccessibilityService.instance
                            if (service == null) {
                                updateStatus("无障碍服务未连接，无法执行发送手势。")
                                return@analyzeSendTargets
                            }

                            val ok = service.performGestureSend(text, targets)
                            updateStatus(
                                if (ok) {
                                    "已执行 VLM 发送流程，请回到微信确认消息是否发出。"
                                } else {
                                    "VLM 已定位控件，但发送流程未完成，请查看 WeChatService 日志。"
                                }
                            )
                        } catch (t: Throwable) {
                            Log.e(TAG, "analyzeSendTargets callback crashed", t)
                            updateStatus("发送链分析回调异常：${t.javaClass.simpleName}")
                        }
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "capture callback crashed", t)
                    updateStatus("发送链截图回调异常：${t.javaClass.simpleName}")
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "performCaptureLocateAndSend crashed", t)
            updateStatus("发送链执行异常：${t.javaClass.simpleName}")
        }
    }

    private fun performCaptureAnalyzeAndReply(replyText: String) {
        val analyzer = vlmAnalyzer ?: run {
            finishAnalyzeAndReplyRun("analyzer_null")
            updateStatus("VLM 尚未就绪，无法执行识别并回复。")
            return
        }

        updateStatus("正在截图、识别最近一条消息并准备自动回复。")
        try {
            screenCaptureManager.capture { bitmap ->
                try {
                    if (bitmap == null) {
                        finishAnalyzeAndReplyRun("bitmap_null")
                        updateStatus("识别并回复流程截图失败，请确认微信单聊页仍在前台。")
                        return@capture
                    }

                    val chatRoi = screenCaptureManager.clipChatArea(bitmap)
                    val latestMessageRoi = screenCaptureManager.clipLatestMessageArea(chatRoi)
                    Log.i(
                        TAG,
                        "[VLM] analyze-and-reply roi width=${latestMessageRoi.width} height=${latestMessageRoi.height}"
                    )
                    analyzer.analyzeLatestMessage(latestMessageRoi) { result ->
                        try {
                            if (result == null) {
                                finishAnalyzeAndReplyRun("analyze_null")
                                updateAnalysisResult("VLM 未返回可用的最近消息识别结果。", "本次未返回结果")
                                return@analyzeLatestMessage
                            }
                            if (hasReadableLatestMessage(result)) {
                                proceedAnalyzeAndReplyWithResult(bitmap, replyText, result)
                            } else {
                                Log.i(TAG, "[VLM] latest-message crop returned empty text, retrying with wider chat ROI")
                                analyzer.analyzeLatestMessage(chatRoi) { fallbackResult ->
                                    try {
                                        val finalResult = when {
                                            fallbackResult == null -> result
                                            hasReadableLatestMessage(fallbackResult) -> fallbackResult
                                            else -> fallbackResult
                                        }
                                        proceedAnalyzeAndReplyWithResult(bitmap, replyText, finalResult)
                                    } catch (t: Throwable) {
                                        finishAnalyzeAndReplyRun("fallback_analyze_callback_exception")
                                        Log.e(TAG, "Analyze-and-reply fallback VLM callback crashed", t)
                                        updateStatus("识别并回复二次识别回调异常：${t.javaClass.simpleName}")
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            finishAnalyzeAndReplyRun("analyze_callback_exception")
                            Log.e(TAG, "Analyze-and-reply VLM callback crashed", t)
                            updateStatus("识别并回复分析回调异常：${t.javaClass.simpleName}")
                        }
                    }
                } catch (t: Throwable) {
                    finishAnalyzeAndReplyRun("capture_callback_exception")
                    Log.e(TAG, "Analyze-and-reply capture callback crashed", t)
                    updateStatus("识别并回复截图回调异常：${t.javaClass.simpleName}")
                }
            }
        } catch (t: Throwable) {
            finishAnalyzeAndReplyRun("perform_exception")
            Log.e(TAG, "performCaptureAnalyzeAndReply crashed", t)
            updateStatus("识别并回复流程异常：${t.javaClass.simpleName}")
        }
    }

    private fun proceedAnalyzeAndReplyWithResult(bitmap: android.graphics.Bitmap, replyText: String, result: VlmResult) {
        val analyzer = vlmAnalyzer ?: run {
            finishAnalyzeAndReplyRun("analyzer_null_after_result")
            updateStatus("VLM 已释放，无法继续执行自动回复。")
            return
        }

        Log.i(TAG, "[VLM] analyze-and-reply result=${result.rawJson}")
        updateAnalysisResult(result.message, result.extractedText, result.rawJson)
        analyzer.analyzeSendTargets(bitmap) { targets ->
            try {
                if (targets == null) {
                    finishAnalyzeAndReplyRun("targets_null")
                    updateStatus("已识别消息，但未能定位输入框和发送按钮。")
                    return@analyzeSendTargets
                }

                Log.i(TAG, "[SEND] analyze-and-reply send target result=${targets.rawJson}")
                val service = WeChatAccessibilityService.instance
                if (service == null) {
                    finishAnalyzeAndReplyRun("service_null")
                    updateStatus("无障碍服务未连接，无法执行自动回复手势。")
                    return@analyzeSendTargets
                }

                val ok = service.performGestureSend(replyText, targets)
                if (ok) {
                    updateStatus("已识别最近消息，正在尝试自动回复“$replyText”。")
                    Log.i(TAG, "[SEND] analyze-and-reply gesture flow issued, waiting for WeChatService follow-up logs")
                    scheduleAnalyzeAndReplyFinish("gesture_followup_timeout", 6000L)
                } else {
                    finishAnalyzeAndReplyRun("send_failed")
                    updateStatus("已识别最近消息，但自动回复流程未完成，请查看 WeChatService 日志。")
                }
            } catch (t: Throwable) {
                finishAnalyzeAndReplyRun("send_target_callback_exception")
                Log.e(TAG, "Analyze-and-reply send target callback crashed", t)
                updateStatus("自动回复定位回调异常：${t.javaClass.simpleName}")
            }
        }
    }

    private fun hasReadableLatestMessage(result: VlmResult): Boolean {
        return try {
            val root = JSONObject(result.rawJson)
            root.optString("last_message_text").trim().isNotBlank()
        } catch (_: Throwable) {
            false
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        createNotificationChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureForegroundForFollowUpWork(text: String) {
        try {
            startForegroundCompat(buildNotification("屏幕截图服务运行中", text))
        } catch (t: Throwable) {
            Log.e(TAG, "ensureForegroundForFollowUpWork crashed", t)
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) {
            return
        }
        val channel = NotificationChannel(
            CHANNEL_ID,
            "屏幕截图服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "用于保持 MediaProjection 前台服务"
        }
        manager.createNotificationChannel(channel)
    }

    private fun updateStatus(message: String) {
        Log.i(TAG, message)
        CaptureDebugStore.lastMessage = message
    }

    private fun updateAnalysisResult(message: String, analysis: String, rawJson: String? = null) {
        Log.i(TAG, "[VLM] analysis updated length=${analysis.length}")
        CaptureDebugStore.lastMessage = message
        CaptureDebugStore.lastAnalysis = analysis
        if (rawJson != null) {
            CaptureDebugStore.lastRawJson = rawJson
            CaptureDebugStore.lastRawJsonPath = saveDebugResultFile(rawJson)
        }
    }

    private fun saveDebugResultFile(rawJson: String): String {
        return try {
            val dir = File(filesDir, "vlm-debug").apply { mkdirs() }
            val file = File(dir, "vlm-result-${System.currentTimeMillis()}.json")
            file.writeText(rawJson, Charsets.UTF_8)
            Log.i(TAG, "[VLM] raw json saved path=${file.absolutePath}")
            file.absolutePath
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to save VLM debug result file", t)
            "保存失败：${t.javaClass.simpleName}"
        }
    }

    private fun finishAnalyzeAndReplyRun(stage: String) {
        if (analyzeAndReplyRunning) {
            Log.i(TAG, "[SEND] analyze-and-reply finished stage=$stage")
        }
        analyzeAndReplyRunning = false
    }

    private fun scheduleAnalyzeAndReplyFinish(stage: String, delayMs: Long) {
        mainHandler.postDelayed({
            finishAnalyzeAndReplyRun(stage)
        }, delayMs)
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        analyzeAndReplyRunning = false
        CaptureDebugStore.nativeReady = false
        CaptureDebugStore.vlmReady = false
        screenCaptureManager.release()
        mnnEngine.release()
    }
}
