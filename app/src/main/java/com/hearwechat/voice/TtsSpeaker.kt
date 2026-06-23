package com.hearwechat.voice

import android.content.Context
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale

/**
 * TTS wrapper with explicit engine binding for ROMs where the default
 * TextToSpeech constructor fails to attach to the system engine.
 */
class TtsSpeaker(private val context: Context) {

    companion object {
        private const val TAG = "TtsSpeaker"
    }

    private val appContext = context.applicationContext
    private var tts: TextToSpeech? = null
    private var isReady = false
    private var lastUtteranceId = 0
    private var initListener: ((Boolean, String) -> Unit)? = null

    init {
        val preferredEngine = readPreferredEngine()
        Log.i(TAG, "Preferred TTS engine: ${preferredEngine ?: "system-default"}")

        tts = if (preferredEngine.isNullOrBlank()) {
            TextToSpeech(appContext) { status ->
                handleInitResult(status)
            }
        } else {
            TextToSpeech(appContext, { status ->
                handleInitResult(status)
            }, preferredEngine)
        }
    }

    fun speak(text: String) {
        if (!isReady) {
            Log.w(TAG, "Skip speaking because TTS is not ready")
            return
        }

        val id = "utterance_${lastUtteranceId++}"
        val result = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        Log.i(TAG, "Speak requested, result=$result, text=$text")
    }

    fun isReady(): Boolean = isReady

    fun setOnInitListener(listener: (Boolean, String) -> Unit) {
        initListener = listener
        if (tts != null) {
            listener(isReady, if (isReady) "TTS 已就绪" else "TTS 初始化中或未就绪")
        }
    }

    fun stop() {
        tts?.stop()
    }

    fun release() {
        tts?.stop()
        tts?.shutdown()
        tts = null
    }

    private fun handleInitResult(status: Int) {
        val engines = logInstalledEngines()

        if (status == TextToSpeech.SUCCESS) {
            val result = setBestLanguage()
            val languageConfigured = result != TextToSpeech.LANG_MISSING_DATA &&
                result != TextToSpeech.LANG_NOT_SUPPORTED
            isReady = true

            tts?.setSpeechRate(1.0f)
            tts?.setPitch(1.0f)
            tts?.setOnUtteranceProgressListener(
                object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {}
                    override fun onError(utteranceId: String?) {
                        Log.e(TAG, "TTS utterance error: $utteranceId")
                    }
                }
            )

            val message = if (languageConfigured) {
                "TTS 初始化完成"
            } else {
                "TTS 已初始化，将使用系统默认语音"
            }
            Log.i(TAG, message)
            initListener?.invoke(true, message)
        } else {
            isReady = false
            val message = if (engines.isBlank()) {
                "TTS 初始化失败，当前系统未向第三方应用暴露可用语音引擎，status=$status"
            } else {
                "TTS 初始化失败，status=$status"
            }
            Log.e(TAG, message)
            initListener?.invoke(false, message)
        }
    }

    private fun setBestLanguage(): Int {
        val candidates = listOf(
            Locale.SIMPLIFIED_CHINESE,
            Locale.CHINESE,
            Locale.getDefault()
        )

        var lastResult = TextToSpeech.LANG_NOT_SUPPORTED
        for (locale in candidates) {
            lastResult = tts?.setLanguage(locale) ?: TextToSpeech.LANG_NOT_SUPPORTED
            if (lastResult != TextToSpeech.LANG_MISSING_DATA &&
                lastResult != TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                Log.i(TAG, "Using TTS locale: $locale")
                return lastResult
            }
        }

        Log.w(TAG, "No preferred locale accepted, fallback to engine default voice")
        return lastResult
    }

    private fun readPreferredEngine(): String? {
        return try {
            Settings.Secure.getString(
                appContext.contentResolver,
                Settings.Secure.TTS_DEFAULT_SYNTH
            )
        } catch (e: Exception) {
            Log.w(TAG, "Unable to read preferred TTS engine", e)
            null
        }
    }

    private fun logInstalledEngines(): String {
        try {
            val engines = tts?.engines.orEmpty().joinToString { engine ->
                "${engine.name}(${engine.label})"
            }
            Log.i(TAG, "Available TTS engines: $engines")
            return engines
        } catch (e: Exception) {
            Log.w(TAG, "Unable to enumerate TTS engines", e)
            return ""
        }
    }
}
