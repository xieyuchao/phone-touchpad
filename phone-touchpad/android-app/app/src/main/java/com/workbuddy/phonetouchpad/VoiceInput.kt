package com.workbuddy.phonetouchpad

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * 语音输入封装 — 按住说话, 松开把识别文本交给上层打字到电脑。
 *
 * 主通道: 系统 SpeechRecognizer (小米 mibrain AsrService / 讯飞等)。
 * 失败时通过 onError 上报错误码, 上层可切换 ACTION_RECOGNIZE_SPEECH 兜底界面。
 */
class VoiceInput(
    private val context: Context,
    private val onPartial: (String) -> Unit,
    private val onResult: (String) -> Unit,
    private val onError: (msg: String, code: Int) -> Unit
) {

    companion object {
        private const val TAG = "VoiceInput"
    }

    private var recognizer: SpeechRecognizer? = null
    private var listening = false

    val isAvailable: Boolean
        get() = SpeechRecognizer.isRecognitionAvailable(context)

    fun start() {
        if (listening) return
        if (!isAvailable) {
            onError("系统无语音识别服务", SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
            return
        }
        val r = recognizer ?: try {
            SpeechRecognizer.createSpeechRecognizer(context).also {
                recognizer = it
                it.setRecognitionListener(listener)
            }
        } catch (e: Exception) {
            Log.w(TAG, "createSpeechRecognizer failed", e)
            onError("无法创建语音识别: ${e.message}", SpeechRecognizer.ERROR_CLIENT)
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "对着手机说话")
        }
        listening = true
        try {
            Log.i(TAG, "startListening")
            r.startListening(intent)
        } catch (e: Exception) {
            listening = false
            Log.w(TAG, "startListening failed", e)
            onError("无法启动语音识别: ${e.message}", SpeechRecognizer.ERROR_CLIENT)
        }
    }

    /** 松开按钮: 结束录音, 等待最终结果 */
    fun stop() {
        if (!listening) return
        try {
            recognizer?.stopListening()
        } catch (_: Exception) {
        }
    }

    /** 取消本次识别 (按住时间太短时用) */
    fun cancel() {
        listening = false
        try {
            recognizer?.cancel()
        } catch (_: Exception) {
        }
    }

    fun destroy() {
        listening = false
        recognizer?.destroy()
        recognizer = null
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull().orEmpty()
            if (text.isNotEmpty()) onPartial(text)
        }

        override fun onResults(results: Bundle?) {
            listening = false
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull().orEmpty()
            Log.i(TAG, "onResults: ${text.length} chars")
            if (text.isNotEmpty()) onResult(text) else onError("没有识别到内容", SpeechRecognizer.ERROR_NO_MATCH)
        }

        override fun onError(error: Int) {
            listening = false
            Log.w(TAG, "onError: $error")
            val msg = when (error) {
                SpeechRecognizer.ERROR_AUDIO -> "录音错误"
                SpeechRecognizer.ERROR_CLIENT -> "客户端错误"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "缺少录音权限"
                SpeechRecognizer.ERROR_NETWORK -> "网络错误"
                SpeechRecognizer.ERROR_NO_MATCH -> "没有识别到内容"
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "识别服务繁忙"
                SpeechRecognizer.ERROR_SERVER -> "识别服务错误"
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没有听到声音"
                else -> "识别失败 ($error)"
            }
            onError(msg, error)
        }
    }
}
