package com.myreader.feature.reader

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

class TtsReadAloudManager(
    context: Context,
    private val onChapterFinished: () -> Unit
) {
    private var tts: TextToSpeech? = null
    private var ready = false
    private var pendingChunks: List<String> = emptyList()
    private var chunkCursor = 0

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _speechRate = MutableStateFlow(1.05f)
    val speechRate: StateFlow<Float> = _speechRate.asStateFlow()

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ready = true
                tts?.language = Locale.SIMPLIFIED_CHINESE
                tts?.setSpeechRate(_speechRate.value)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onError(utteranceId: String?) {
                        _isSpeaking.value = false
                    }
                    override fun onDone(utteranceId: String?) {
                        if (!_isSpeaking.value) return
                        chunkCursor++
                        if (chunkCursor < pendingChunks.size) {
                            speakCurrentChunk()
                        } else {
                            _isSpeaking.value = false
                            onChapterFinished()
                        }
                    }
                })
            }
        }
    }

    fun speakText(text: String) {
        if (!ready || text.isBlank()) return
        pendingChunks = splitIntoChunks(text, maxLen = 600)
        chunkCursor = 0
        _isSpeaking.value = true
        speakCurrentChunk()
    }

    fun stop() {
        _isSpeaking.value = false
        tts?.stop()
    }

    fun setRate(rate: Float) {
        val clamped = rate.coerceIn(0.6f, 2.2f)
        _speechRate.value = clamped
        tts?.setSpeechRate(clamped)
    }

    fun release() {
        stop()
        tts?.shutdown()
        tts = null
    }

    private fun speakCurrentChunk() {
        val chunk = pendingChunks.getOrNull(chunkCursor) ?: return
        tts?.speak(chunk, TextToSpeech.QUEUE_FLUSH, null, "utt_$chunkCursor")
    }

    private fun splitIntoChunks(text: String, maxLen: Int): List<String> {
        val paragraphs = text.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        val result = mutableListOf<String>()
        val current = StringBuilder()
        for (p in paragraphs) {
            if (current.length + p.length + 1 > maxLen && current.isNotEmpty()) {
                result.add(current.toString())
                current.clear()
            }
            if (p.length > maxLen) {
                var idx = 0
                while (idx < p.length) {
                    val end = (idx + maxLen).coerceAtMost(p.length)
                    result.add(p.substring(idx, end))
                    idx = end
                }
            } else {
                if (current.isNotEmpty()) current.append("。")
                current.append(p)
            }
        }
        if (current.isNotEmpty()) result.add(current.toString())
        return result
    }
}
