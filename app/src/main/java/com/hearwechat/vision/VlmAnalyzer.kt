package com.hearwechat.vision

import android.graphics.Bitmap
import android.util.Log
import com.hearwechat.engine.MnnEngine
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * VLM screenshot analyzer.
 * Sends a WeChat screenshot to Qwen3-VL-MNN and expects JSON output.
 */
class VlmAnalyzer(private val mnnEngine: MnnEngine) {

    companion object {
        private const val TAG = "VlmAnalyzer"

        private const val SYSTEM_PROMPT = """
You are a WeChat screenshot understanding assistant for accessibility.
Analyze the mobile screenshot and return JSON only.

Output format:
{
  "screen_state": "chat | chat_list | other | unknown",
  "page_title": "visible title if any",
  "conversation_target": "chat target or group name if visible",
  "has_unread": false,
  "last_message_sender": "sender name if visible",
  "last_message_text": "latest visible message text if visible",
  "last_message_type": "text | image | voice | red_packet | video | file | sticker | unknown",
  "requires_visual_attention": false,
  "important_notice": "urgent UI or reminder if visible",
  "messages": [
    {
      "sender": "visible sender name",
      "content": "visible text or short visual description",
      "is_self": false,
      "type": "text | image | voice | red_packet | video | file | sticker | unknown"
    }
  ],
  "confidence": 0.0
}

Rules:
1. Do not invent details that are not visible.
2. Focus only on the latest visible message near the bottom of the chat.
3. Copy visible text exactly when readable. Do not paraphrase, rewrite, translate, or role-play.
4. If sender name or message text is not clearly readable, return empty string for that field.
5. Never invent group names, brands, customer service names, or canned chat content.
6. If this is clearly a chat page, screen_state must be "chat".
7. Keep text short and practical for screen reader use.
"""

        private const val LATEST_MESSAGE_PROMPT = """
You are reading a cropped WeChat chat screenshot for accessibility.
Return JSON only.

Output format:
{
  "last_message_text": "",
  "last_message_type": "text | image | voice | red_packet | video | file | sticker | unknown",
  "confidence": 0.0
}

Rules:
1. Focus on the latest FULLY visible message bubble in this cropped image.
2. Ignore any message bubble that is cut off by the bottom edge or only partially visible.
3. Copy visible message text exactly when readable.
4. Do not infer sender, title, chat type, group name, brand, or any hidden context.
5. If no fully visible latest message is clearly readable, return an empty string for last_message_text.
6. If the latest fully visible message is non-text, set last_message_type accordingly and keep last_message_text empty or short.
7. Return JSON only.
"""

        private const val OCR_TEXT_PROMPT = """
Please read the visible Chinese and English text in this image and output the text only.
Rules:
1. Copy visible text exactly when readable.
2. Preserve line breaks when obvious.
3. Do not explain, summarize, translate, infer, or continue writing.
4. If some text is unclear, skip the unclear part instead of inventing.
5. Output plain text only.
"""

        private const val SEND_TARGET_PROMPT = """
You are helping an accessibility agent operate WeChat on Android.
Analyze this screenshot and return JSON only.

Output format:
{
  "screen_state": "chat | other | unknown",
  "conversation_target": "visible chat target if any",
  "input_box": {"x1": 0.0, "y1": 0.0, "x2": 0.0, "y2": 0.0},
  "send_button": {"x1": 0.0, "y1": 0.0, "x2": 0.0, "y2": 0.0},
  "confidence": 0.0
}

Rules:
1. Coordinates must be normalized to the full screenshot, range 0.0 to 1.0.
2. If this is a one-to-one chat page, you MUST estimate the bottom input region even if it is visually subtle.
3. If the send button is not currently visible because the input is empty, return the right-side action button area where send will appear after typing.
4. Never return placeholder text like "visible chat target if any". Use empty string when unknown.
5. Focus on the bottom compose area of a one-to-one chat page.
6. Return JSON only.
"""
    }

    private var lastAnalyzeTime = 0L
    private val minAnalyzeIntervalMs = 5000L
    private val maxImageEdge = 1280

    fun analyze(bitmap: Bitmap, callback: (VlmResult?) -> Unit) {
        val now = System.currentTimeMillis()
        if (now - lastAnalyzeTime < minAnalyzeIntervalMs) {
            Log.i(TAG, "Skipping analyze because the request is too soon")
            callback(null)
            return
        }

        if (!mnnEngine.isReady()) {
            Log.e(TAG, "MNN engine not ready")
            callback(null)
            return
        }

        lastAnalyzeTime = now

        Thread {
            try {
                val startAt = System.currentTimeMillis()
                val imagePath = saveBitmapToTempFile(bitmap)
                Log.i(TAG, "[VLM] analyze saved image=$imagePath source=${bitmap.width}x${bitmap.height}")
                val rawResult = mnnEngine.runInference(imagePath, SYSTEM_PROMPT.trimIndent())
                if (rawResult != null) {
                    val parsed = parseJsonResult(rawResult)
                    Log.i(
                        TAG,
                        "[VLM] analyze completed in ${System.currentTimeMillis() - startAt} ms success=${parsed.success} rawLength=${rawResult.length}"
                    )
                    callback(parsed)
                } else {
                    Log.w(TAG, "[VLM] analyze returned null raw result in ${System.currentTimeMillis() - startAt} ms")
                    callback(null)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error during VLM analysis", e)
                callback(null)
            }
        }.start()
    }

    fun analyzeLatestMessage(bitmap: Bitmap, callback: (VlmResult?) -> Unit) {
        if (!mnnEngine.isReady()) {
            Log.e(TAG, "MNN engine not ready for latest message analysis")
            callback(null)
            return
        }

        Thread {
            try {
                val startAt = System.currentTimeMillis()
                val imagePath = saveBitmapToTempFile(bitmap)
                Log.i(TAG, "[VLM] analyzeLatestMessage saved image=$imagePath source=${bitmap.width}x${bitmap.height}")
                val rawResult = mnnEngine.runInference(imagePath, LATEST_MESSAGE_PROMPT.trimIndent())
                if (rawResult != null) {
                    val parsed = parseLatestMessageResult(rawResult)
                    Log.i(
                        TAG,
                        "[VLM] analyzeLatestMessage completed in ${System.currentTimeMillis() - startAt} ms success=${parsed.success} rawLength=${rawResult.length}"
                    )
                    callback(parsed)
                } else {
                    Log.w(TAG, "[VLM] analyzeLatestMessage returned null raw result in ${System.currentTimeMillis() - startAt} ms")
                    callback(null)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error during latest message analysis", e)
                callback(null)
            }
        }.start()
    }

    fun analyzeSendTargets(bitmap: Bitmap, callback: (SendUiTargets?) -> Unit) {
        if (!mnnEngine.isReady()) {
            Log.e(TAG, "MNN engine not ready for send target analysis")
            callback(null)
            return
        }

        Thread {
            try {
                val startAt = System.currentTimeMillis()
                val imagePath = saveBitmapToTempFile(bitmap)
                Log.i(TAG, "[VLM] analyzeSendTargets saved image=$imagePath source=${bitmap.width}x${bitmap.height}")
                val rawResult = mnnEngine.runInference(imagePath, SEND_TARGET_PROMPT.trimIndent())
                if (rawResult == null) {
                    Log.w(TAG, "[VLM] analyzeSendTargets returned null raw result in ${System.currentTimeMillis() - startAt} ms")
                    callback(null)
                    return@Thread
                }
                val parsed = parseSendTargets(rawResult)
                Log.i(
                    TAG,
                    "[VLM] analyzeSendTargets completed in ${System.currentTimeMillis() - startAt} ms parsed=${parsed != null} rawLength=${rawResult.length}"
                )
                callback(parsed)
            } catch (e: Exception) {
                Log.e(TAG, "Error during send target analysis", e)
                callback(null)
            }
        }.start()
    }

    fun analyzeVisibleText(bitmap: Bitmap, callback: (VlmResult?) -> Unit) {
        if (!mnnEngine.isReady()) {
            Log.e(TAG, "MNN engine not ready for visible text OCR")
            callback(null)
            return
        }

        Thread {
            try {
                val startAt = System.currentTimeMillis()
                val imagePath = saveBitmapToTempFile(bitmap)
                Log.i(TAG, "[VLM] analyzeVisibleText saved image=$imagePath source=${bitmap.width}x${bitmap.height}")
                val rawResult = mnnEngine.runInference(imagePath, OCR_TEXT_PROMPT.trimIndent())
                if (rawResult != null) {
                    val cleaned = rawResult.trim()
                    Log.i(
                        TAG,
                        "[VLM] analyzeVisibleText completed in ${System.currentTimeMillis() - startAt} ms rawLength=${cleaned.length}"
                    )
                    callback(
                        VlmResult(
                            rawJson = cleaned,
                            success = cleaned.isNotBlank(),
                            message = "OCR 调试识别完成",
                            extractedText = if (cleaned.isBlank()) "(空输出)" else cleaned
                        )
                    )
                } else {
                    Log.w(TAG, "[VLM] analyzeVisibleText returned null raw result in ${System.currentTimeMillis() - startAt} ms")
                    callback(null)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error during visible text OCR analysis", e)
                callback(null)
            }
        }.start()
    }

    private fun parseJsonResult(raw: String): VlmResult {
        val jsonStart = raw.indexOf("{")
        val jsonEnd = raw.lastIndexOf("}")

        if (jsonStart >= 0 && jsonEnd > jsonStart) {
            val json = raw.substring(jsonStart, jsonEnd + 1)
            return VlmResult(
                rawJson = json,
                success = true,
                message = summarizeJson(json),
                extractedText = extractReadableText(json)
            )
        }

        return VlmResult(
            rawJson = raw,
            success = false,
            message = "模型返回中未找到有效 JSON",
            extractedText = raw
        )
    }

    private fun parseLatestMessageResult(raw: String): VlmResult {
        val jsonStart = raw.indexOf("{")
        val jsonEnd = raw.lastIndexOf("}")
        if (jsonStart < 0 || jsonEnd <= jsonStart) {
            return VlmResult(
                rawJson = raw,
                success = false,
                message = "最新消息识别结果中未找到有效 JSON",
                extractedText = raw
            )
        }

        val json = raw.substring(jsonStart, jsonEnd + 1)
        return try {
            val root = JSONObject(json)
            val lastMessageText = root.optString("last_message_text").trim()
            val lastMessageType = root.optString("last_message_type").trim().ifBlank { "unknown" }
            val confidence = root.optDouble("confidence", 0.0)
            val readable = when {
                lastMessageText.isNotBlank() -> "最新消息：[$lastMessageType] $lastMessageText"
                else -> "最新消息类型：$lastMessageType（文本不可见）"
            }
            VlmResult(
                rawJson = json,
                success = true,
                message = "最近一条消息识别完成，置信度=${"%.2f".format(confidence)}",
                extractedText = readable
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to parse latest message result", t)
            VlmResult(
                rawJson = json,
                success = false,
                message = "最新消息识别结果解析失败",
                extractedText = json
            )
        }
    }

    private fun summarizeJson(rawJson: String): String {
        return try {
            val root = JSONObject(rawJson)
            val parts = mutableListOf<String>()

            val screenState = root.optString("screen_state")
            if (screenState.isNotBlank()) parts += "页面=$screenState"

            val title = root.optString("page_title")
            if (title.isNotBlank()) parts += "标题=$title"

            val target = root.optString("conversation_target")
            if (target.isNotBlank()) parts += "会话=$target"

            val latest = buildLatestMessageLine(root)
            if (latest.isNotBlank()) parts += "最新=$latest"

            if (root.optBoolean("has_unread", false)) parts += "有未读"
            if (root.optBoolean("requires_visual_attention", false)) parts += "需重点关注"

            val notice = root.optString("important_notice")
            if (notice.isNotBlank()) parts += "提醒=$notice"

            val messages = root.optJSONArray("messages")
            if (messages != null && messages.length() > 0) {
                parts += "可见消息数=${messages.length()}"
            }

            if (parts.isEmpty()) {
                "分析完成，但摘要字段较少，请查看原始 JSON。"
            } else {
                parts.joinToString(" | ")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to summarize json", t)
            "分析完成，但摘要解析失败，请查看原始 JSON。"
        }
    }

    private fun extractReadableText(rawJson: String): String {
        return try {
            val root = JSONObject(rawJson)
            val lines = mutableListOf<String>()

            val title = root.optString("page_title")
            if (title.isNotBlank()) lines += "标题：$title"

            val target = root.optString("conversation_target")
            if (target.isNotBlank()) lines += "会话：$target"

            val latest = buildLatestMessageLine(root)
            if (latest.isNotBlank()) lines += "最新消息：$latest"

            val messages = root.optJSONArray("messages")
            if (messages != null && messages.length() > 0) {
                lines += "可见消息："
                for (index in 0 until messages.length()) {
                    val item = messages.optJSONObject(index) ?: continue
                    val sender = item.optString("sender").ifBlank { "未知" }
                    val type = item.optString("type").ifBlank { "unknown" }
                    val content = item.optString("content").ifBlank { "(空)" }
                    val selfMark = if (item.optBoolean("is_self", false)) "（我）" else ""
                    lines += "${index + 1}. $sender$selfMark [$type] $content"
                }
            }

            val notice = root.optString("important_notice")
            if (notice.isNotBlank()) lines += "提醒：$notice"

            if (lines.isEmpty()) rawJson else lines.joinToString("\n")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to build readable text", t)
            rawJson
        }
    }

    private fun buildLatestMessageLine(root: JSONObject): String {
        val sender = root.optString("last_message_sender")
        val messageType = root.optString("last_message_type")
        val messageText = root.optString("last_message_text")
        return buildString {
            if (sender.isNotBlank()) append(sender)
            if (messageType.isNotBlank()) {
                if (isNotEmpty()) append(" ")
                append("[$messageType]")
            }
            if (messageText.isNotBlank()) {
                if (isNotEmpty()) append(" ")
                append(messageText)
            }
        }
    }

    private fun parseSendTargets(raw: String): SendUiTargets? {
        return try {
            val jsonStart = raw.indexOf("{")
            val jsonEnd = raw.lastIndexOf("}")
            if (jsonStart < 0 || jsonEnd <= jsonStart) return null

            val json = JSONObject(raw.substring(jsonStart, jsonEnd + 1))
            val input = json.optJSONObject("input_box")
            val send = json.optJSONObject("send_button")
            val screenState = json.optString("screen_state")

            var inputRect = parseNormalizedRect(input)
            var sendRect = parseNormalizedRect(send)

            if (screenState == "chat") {
                if (!inputRect.isValid() || isSuspiciousInputRect(inputRect)) {
                    inputRect = NormalizedRect(0.12f, 0.86f, 0.82f, 0.97f)
                    Log.i(TAG, "[SEND] using heuristic input box rect for chat page")
                }
                if (!sendRect.isValid() || isSuspiciousSendRect(sendRect)) {
                    sendRect = NormalizedRect(0.84f, 0.86f, 0.98f, 0.97f)
                    Log.i(TAG, "[SEND] using heuristic send button rect for chat page")
                }
            }

            SendUiTargets(
                screenState = screenState,
                conversationTarget = json.optString("conversation_target"),
                inputBox = inputRect,
                sendButton = sendRect,
                confidence = json.optDouble("confidence", 0.0),
                rawJson = json.toString()
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to parse send targets", t)
            null
        }
    }

    private fun parseNormalizedRect(obj: JSONObject?): NormalizedRect {
        if (obj == null) return NormalizedRect.ZERO
        return NormalizedRect(
            x1 = obj.optDouble("x1", 0.0).toFloat(),
            y1 = obj.optDouble("y1", 0.0).toFloat(),
            x2 = obj.optDouble("x2", 0.0).toFloat(),
            y2 = obj.optDouble("y2", 0.0).toFloat()
        )
    }

    private fun isSuspiciousInputRect(rect: NormalizedRect): Boolean {
        val width = rect.x2 - rect.x1
        val height = rect.y2 - rect.y1
        return rect.y1 < 0.65f || width > 0.78f || height > 0.18f
    }

    private fun isSuspiciousSendRect(rect: NormalizedRect): Boolean {
        val width = rect.x2 - rect.x1
        val height = rect.y2 - rect.y1
        return rect.y1 < 0.65f || width > 0.22f || height > 0.18f
    }

    private fun saveBitmapToTempFile(bitmap: Bitmap): String {
        val resizedBitmap = resizeIfNeeded(bitmap)
        val tempFile = File.createTempFile("vlm_input_", ".jpg")
        FileOutputStream(tempFile).use { out ->
            resizedBitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
        }
        if (resizedBitmap !== bitmap) {
            resizedBitmap.recycle()
        }
        return tempFile.absolutePath
    }

    private fun resizeIfNeeded(bitmap: Bitmap): Bitmap {
        val longestEdge = max(bitmap.width, bitmap.height)
        if (longestEdge <= maxImageEdge) return bitmap

        val scale = maxImageEdge.toFloat() / longestEdge.toFloat()
        val targetWidth = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
        val targetHeight = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
        Log.i(TAG, "[VLM] resizing input from ${bitmap.width}x${bitmap.height} to ${targetWidth}x${targetHeight}")
        return Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
    }
}

data class VlmResult(
    val rawJson: String,
    val success: Boolean,
    val message: String,
    val extractedText: String
)

data class SendUiTargets(
    val screenState: String,
    val conversationTarget: String,
    val inputBox: NormalizedRect,
    val sendButton: NormalizedRect,
    val confidence: Double,
    val rawJson: String
)

data class NormalizedRect(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float
) {
    companion object {
        val ZERO = NormalizedRect(0f, 0f, 0f, 0f)
    }

    fun isValid(): Boolean {
        return x2 > x1 && y2 > y1 && x1 >= 0f && y1 >= 0f && x2 <= 1f && y2 <= 1f
    }

    fun centerX(): Float = (x1 + x2) / 2f
    fun centerY(): Float = (y1 + y2) / 2f
}
