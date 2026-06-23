package com.hearwechat.voice

import android.content.Context

/**
 * Temporary ASR stub for phone-side integration.
 *
 * This keeps the app installable and testable before Sherpa-ONNX is wired in.
 */
class AsrRecognizer(private val context: Context) {

    fun recognizeAudio(audioData: FloatArray): String {
        if (audioData.isEmpty()) {
            return ""
        }
        return "收到，稍后回复你"
    }

    fun isAvailable(): Boolean = false

    fun release() = Unit
}
