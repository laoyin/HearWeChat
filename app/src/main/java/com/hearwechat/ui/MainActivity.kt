package com.hearwechat.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hearwechat.service.MediaProjectionForegroundService
import com.hearwechat.service.WeChatAccessibilityService
import com.hearwechat.service.WeChatNotificationListenerService
import com.hearwechat.vision.ScreenCaptureManager
import com.hearwechat.voice.AsrRecognizer
import com.hearwechat.voice.TtsSpeaker

class MainActivity : ComponentActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val DELAYED_CAPTURE_MS = 5000L
        private const val TEST_REPLY_TEXT = "收到，我稍后回复你。"
    }

    private lateinit var ttsSpeaker: TtsSpeaker
    private lateinit var asrRecognizer: AsrRecognizer

    private var uiState by mutableStateOf(
        MainUiState(
            accessibilityEnabled = false,
            notificationEnabled = false,
            vlmReady = CaptureDebugStore.vlmReady,
            screenCaptureReady = false,
            nativeReady = CaptureDebugStore.nativeReady,
            ttsReady = false,
            lastMessage = CaptureDebugStore.lastMessage,
            lastAnalysis = CaptureDebugStore.lastAnalysis,
            lastRawJson = CaptureDebugStore.lastRawJson,
            lastRawJsonPath = CaptureDebugStore.lastRawJsonPath
        )
    )

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        updateStatusMessage(
            if (isGranted) {
                "录音权限已授予。当前可以继续联调通知、无障碍、截图和 VLM。"
            } else {
                "录音权限未授予。当前不影响截图、VLM 和无障碍联调。"
            }
        )
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        Log.i(
            TAG,
            "screenCaptureLauncher resultCode=${result.resultCode} dataNull=${result.data == null}"
        )

        val granted = result.resultCode == Activity.RESULT_OK && result.data != null
        if (!granted) {
            updateStatusMessage("截图授权被取消，或系统没有返回有效的授权结果。")
            uiState = uiState.copy(screenCaptureReady = false)
            return@registerForActivityResult
        }

        MediaProjectionForegroundService.start(this, result.resultCode, result.data!!)
        window.decorView.postDelayed({
            val ready = ScreenCaptureManager.isProjectionReady()
            Log.i(TAG, "screenCaptureLauncher delayed projectionReady=$ready")
            uiState = uiState.copy(screenCaptureReady = ready)
            updateStatusMessage(
                if (ready) {
                    "截图授权已完成，可以开始共享页面分析。"
                } else {
                    "前台服务已启动，但 MediaProjection 还未就绪。"
                }
            )
        }, 600L)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(TAG, "onCreate")

        ttsSpeaker = TtsSpeaker(this)
        ttsSpeaker.setOnInitListener { ready, message ->
            runOnUiThread {
                uiState = uiState.copy(ttsReady = ready)
                updateStatusMessage(message)
            }
        }
        asrRecognizer = AsrRecognizer(this)

        requestPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)

        setContent {
            HearWeChatMainScreen(uiState)
        }
    }

    override fun onResume() {
        super.onResume()
        val projectionReady = ScreenCaptureManager.isProjectionReady()
        Log.i(TAG, "onResume projectionReady=$projectionReady")
        uiState = uiState.copy(
            accessibilityEnabled = isAccessibilityEnabled(),
            notificationEnabled = WeChatNotificationListenerService.isEnabled(this),
            screenCaptureReady = projectionReady,
            nativeReady = CaptureDebugStore.nativeReady,
            vlmReady = CaptureDebugStore.vlmReady,
            lastMessage = CaptureDebugStore.lastMessage,
            lastAnalysis = CaptureDebugStore.lastAnalysis,
            lastRawJson = CaptureDebugStore.lastRawJson,
            lastRawJsonPath = CaptureDebugStore.lastRawJsonPath
        )
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun HearWeChatMainScreen(state: MainUiState) {
        MaterialTheme {
            Scaffold(
                modifier = Modifier.fillMaxSize(),
                topBar = {
                    TopAppBar(
                        title = { Text("听·见微信") },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    )
                }
            ) { paddingValues ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(paddingValues)
                        .padding(16.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    StatusCard(
                        accessibilityEnabled = state.accessibilityEnabled,
                        notificationEnabled = state.notificationEnabled,
                        vlmReady = state.vlmReady,
                        screenCaptureReady = state.screenCaptureReady,
                        nativeReady = state.nativeReady,
                        ttsReady = state.ttsReady
                    )

                    Button(
                        onClick = { openAccessibilitySettings() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (state.accessibilityEnabled) "无障碍服务已启用" else "打开无障碍服务设置")
                    }

                    OutlinedButton(
                        onClick = { openNotificationListenerSettings() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (state.notificationEnabled) "通知读取已启用" else "打开通知读取设置")
                    }

                    Button(
                        onClick = { startScreenCapture() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("授权屏幕截图")
                    }

                    OutlinedButton(
                        onClick = { requestDelayedCaptureFromService() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("5秒后截图分析")
                    }

                    OutlinedButton(
                        onClick = { requestDebugOcrLatest() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("测试最近缓存图OCR")
                    }

                    OutlinedButton(
                        onClick = { sendTestReplyToCurrentChatV2() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("给当前聊天发送测试消息")
                    }

                    InfoCard("当前联调目标", state.lastMessage)
                    InfoCard("截图内容文字", state.lastAnalysis)
                    InfoCard("VLM 原始 JSON", state.lastRawJson)
                    InfoCard("VLM 调试文件", state.lastRawJsonPath)
                    PerformanceInfo()
                }
            }
        }
    }

    @Composable
    private fun StatusCard(
        accessibilityEnabled: Boolean,
        notificationEnabled: Boolean,
        vlmReady: Boolean,
        screenCaptureReady: Boolean,
        nativeReady: Boolean,
        ttsReady: Boolean
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            )
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("运行状态", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))
                StatusRow("无障碍服务", accessibilityEnabled)
                StatusRow("通知读取", notificationEnabled)
                StatusRow("TTS 播报", ttsReady)
                StatusRow("Native/JNI", nativeReady)
                StatusRow("VLM 模型", vlmReady)
                StatusRow("屏幕截图", screenCaptureReady)
                StatusRow("离线运行", true)
            }
        }
    }

    @Composable
    private fun StatusRow(name: String, enabled: Boolean) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(name)
            Text(
                if (enabled) "已就绪" else "未就绪",
                color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
            )
        }
    }

    @Composable
    private fun InfoCard(title: String, body: String) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer
            )
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))
                Text(body)
            }
        }
    }

    @Composable
    private fun PerformanceInfo() {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            )
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("设备与目标", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))
                Text("设备: REDMI K90 Max")
                Text("芯片: 天玑 9500 (Armv9.3-A SME2)")
                Text("内存: 16GB LPDDR5X")
                Text("当前阶段: 后台通知解析 + 单聊页无障碍判断 + VLM 兜底")
            }
        }
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun openNotificationListenerSettings() {
        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    private fun startScreenCapture() {
        Log.i(TAG, "startScreenCapture")
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun requestDelayedCaptureFromService() {
        if (!ScreenCaptureManager.isProjectionReady()) {
            uiState = uiState.copy(screenCaptureReady = false)
            updateStatusMessage("截图权限尚未完成，请先授权屏幕截图。")
            return
        }

        updateStatusMessage("已向前台服务提交截图分析请求。现在请切到目标页面并停留。")
        MediaProjectionForegroundService.scheduleDelayedAnalyze(this, DELAYED_CAPTURE_MS)
    }

    private fun sendTestReplyToCurrentChat() {
        Log.i(TAG, "sendTestReplyToCurrentChat clicked")
        try {
            val service = WeChatAccessibilityService.instance
            if (service == null) {
                Log.w(TAG, "sendTestReplyToCurrentChat failed because accessibility service instance is null")
                updateStatusMessage("无障碍服务未连接，请先开启无障碍服务并进入微信单聊页。")
                return
            }
            if (!ScreenCaptureManager.isProjectionReady()) {
                updateStatusMessage("发送测试消息前，请先完成屏幕截图授权。")
                return
            }
            Log.i(TAG, "sendTestReplyToCurrentChat scheduling VLM send flow")
            updateStatusMessage("已发起 VLM 发送请求，请保持微信单聊页可见并观察是否自动发送。")
            MediaProjectionForegroundService.requestSendText(this, TEST_REPLY_TEXT)
            Log.i(TAG, "sendTestReplyToCurrentChat requestSendText returned")
        } catch (t: Throwable) {
            Log.e(TAG, "sendTestReplyToCurrentChat crashed", t)
            updateStatusMessage("发送测试消息时发生异常：${t.javaClass.simpleName}")
        }
    }

    private fun sendTestReplyToCurrentChatV2() {
        Log.i(TAG, "sendTestReplyToCurrentChatV2 clicked")
        try {
            val accessibilityConnected = WeChatAccessibilityService.instance != null
            val projectionReady = ScreenCaptureManager.isProjectionReady()
            Log.i(
                TAG,
                "sendTestReplyToCurrentChatV2 state accessibilityConnected=$accessibilityConnected projectionReady=$projectionReady"
            )
            if (!projectionReady) {
                Log.w(TAG, "sendTestReplyToCurrentChatV2 aborted because projection is not ready")
                updateStatusMessage("发送测试消息前，请先完成屏幕截图授权。")
                return
            }
            Log.i(TAG, "sendTestReplyToCurrentChatV2 scheduling analyze-and-reply flow")
            updateStatusMessage("已发起识别并自动回复请求，请保持微信单聊页可见并观察是否自动发送。")
            MediaProjectionForegroundService.requestAnalyzeAndReply(this, TEST_REPLY_TEXT)
            Log.i(TAG, "sendTestReplyToCurrentChatV2 requestAnalyzeAndReply returned")
        } catch (t: Throwable) {
            Log.e(TAG, "sendTestReplyToCurrentChatV2 crashed", t)
            updateStatusMessage("发送测试消息时发生异常：${t.javaClass.simpleName}")
        }
    }

    private fun requestDebugOcrLatest() {
        Log.i(TAG, "requestDebugOcrLatest clicked")
        try {
            updateStatusMessage("已发起手机端 OCR 调试，请查看首页原始结果。")
            MediaProjectionForegroundService.requestDebugOcrLatest(this)
        } catch (t: Throwable) {
            Log.e(TAG, "requestDebugOcrLatest crashed", t)
            updateStatusMessage("发起 OCR 调试时发生异常：${t.javaClass.simpleName}")
        }
    }

    private fun updateStatusMessage(message: String) {
        CaptureDebugStore.lastMessage = message
        runOnUiThread {
            uiState = uiState.copy(lastMessage = message)
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabledServices.contains(packageName, ignoreCase = true)
    }

    override fun onDestroy() {
        super.onDestroy()
        ttsSpeaker.release()
        asrRecognizer.release()
    }

    private data class MainUiState(
        val accessibilityEnabled: Boolean,
        val notificationEnabled: Boolean,
        val vlmReady: Boolean,
        val screenCaptureReady: Boolean,
        val nativeReady: Boolean,
        val ttsReady: Boolean,
        val lastMessage: String,
        val lastAnalysis: String,
        val lastRawJson: String,
        val lastRawJsonPath: String
    )
}
