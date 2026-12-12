package com.myreader.feature.reader

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

data class TtsEngineOption(
    val packageName: String,
    val label: String
)

data class TtsVoiceOption(
    val name: String,
    val localeTag: String
)

data class TtsPluginConfig(
    val endpoint: String = "",
    val voice: String = "zh-CN-XiaoxiaoNeural",
    val rate: Float = 1.0f,
    val pitch: Float = 1.0f
) {
    val isEnabled: Boolean get() = isValidPluginUrl(endpoint)

    companion object {
        fun isValidPluginUrl(raw: String): Boolean {
            val trimmed = raw.trim().lowercase()
            return trimmed.startsWith("https://") || trimmed.startsWith("http://")
        }

        fun buildPluginRequestJson(text: String, config: TtsPluginConfig): String {
            val obj = buildJsonObject {
                put("text", text)
                put("voice", config.voice.ifBlank { "zh-CN-XiaoxiaoNeural" })
                put("rate", config.rate.toDouble())
                put("pitch", config.pitch.toDouble())
            }
            return Json.encodeToString(obj)
        }
    }
}

class TtsReadAloudManager(
    context: Context,
    private val onChapterFinished: () -> Unit
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private var tts: TextToSpeech? = null
    private var mediaPlayer: MediaPlayer? = null
    private var ready = false
    private var pendingChunks: List<String> = emptyList()
    private var chunkCursor = 0
    private var sleepJob: Job? = null
    private var pluginPlayJob: Job? = null
    private var currentTitle: String = "小说听书"
    private var pluginConfig: TtsPluginConfig = TtsPluginConfig()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _speechRate = MutableStateFlow(1.05f)
    val speechRate: StateFlow<Float> = _speechRate.asStateFlow()

    private val _pitch = MutableStateFlow(1.0f)
    val pitch: StateFlow<Float> = _pitch.asStateFlow()

    private val _engines = MutableStateFlow<List<TtsEngineOption>>(emptyList())
    val engines: StateFlow<List<TtsEngineOption>> = _engines.asStateFlow()

    private val _voices = MutableStateFlow<List<TtsVoiceOption>>(emptyList())
    val voices: StateFlow<List<TtsVoiceOption>> = _voices.asStateFlow()

    private val _selectedEngine = MutableStateFlow("")
    val selectedEngine: StateFlow<String> = _selectedEngine.asStateFlow()

    private val _selectedVoice = MutableStateFlow("")
    val selectedVoice: StateFlow<String> = _selectedVoice.asStateFlow()

    private val _sleepRemainingMinutes = MutableStateFlow(0)
    val sleepRemainingMinutes: StateFlow<Int> = _sleepRemainingMinutes.asStateFlow()

    private val focusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS || focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            stop()
        }
    }

    private var focusRequest: AudioFocusRequest? = null

    init {
        initEngine("")
    }

    fun initEngine(enginePackage: String) {
        ready = false
        tts?.shutdown()
        _selectedEngine.value = enginePackage
        val listener = TextToSpeech.OnInitListener { status ->
            if (status == TextToSpeech.SUCCESS) {
                ready = true
                val engine = tts ?: return@OnInitListener
                engine.language = Locale.SIMPLIFIED_CHINESE
                engine.setSpeechRate(_speechRate.value)
                engine.setPitch(_pitch.value)
                _engines.value = runCatching {
                    engine.engines.map { TtsEngineOption(it.name, it.label) }
                }.getOrDefault(emptyList())
                _voices.value = runCatching {
                    engine.voices.orEmpty()
                        .sortedWith(compareBy({ it.locale.toLanguageTag() }, { it.name }))
                        .map { TtsVoiceOption(it.name, it.locale.toLanguageTag()) }
                }.getOrDefault(emptyList())
                if (_selectedVoice.value.isNotBlank()) {
                    applyVoice(_selectedVoice.value)
                }
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onError(utteranceId: String?) {
                        _isSpeaking.value = false
                    }
                    override fun onDone(utteranceId: String?) {
                        if (!_isSpeaking.value) return
                        advanceOrFinish()
                    }
                })
            }
        }
        tts = if (enginePackage.isBlank()) {
            TextToSpeech(appContext, listener)
        } else {
            TextToSpeech(appContext, listener, enginePackage)
        }
    }

    fun applyVoice(voiceName: String) {
        _selectedVoice.value = voiceName
        val engine = tts ?: return
        val matched = runCatching { engine.voices?.firstOrNull { it.name == voiceName } }.getOrNull()
        if (matched != null) {
            engine.voice = matched
        }
    }

    fun setPluginConfig(config: TtsPluginConfig) {
        pluginConfig = config
    }

    fun setSleepTimerMinutes(minutes: Int) {
        sleepJob?.cancel()
        if (minutes <= 0) {
            _sleepRemainingMinutes.value = 0
            return
        }
        _sleepRemainingMinutes.value = minutes
        sleepJob = scope.launch {
            var remaining = minutes
            while (remaining > 0) {
                delay(60_000L)
                remaining--
                _sleepRemainingMinutes.value = remaining
            }
            stop()
        }
    }

    fun speakText(text: String, title: String = currentTitle) {
        if (text.isBlank()) return
        currentTitle = title
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        focusRequest = req
        audioManager.requestAudioFocus(req)

        pendingChunks = splitIntoChunks(text, maxLen = 600)
        chunkCursor = 0
        if (pendingChunks.isEmpty()) return

        _isSpeaking.value = true
        publishNotification(true)
        speakCurrentChunk()
    }

    fun stop() {
        _isSpeaking.value = false
        pluginPlayJob?.cancel()
        runCatching { tts?.stop() }
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null
        focusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        AudioPlaybackBridge.stop(appContext)
    }

    fun setRate(rate: Float) {
        val clamped = rate.coerceIn(0.6f, 2.2f)
        _speechRate.value = clamped
        tts?.setSpeechRate(clamped)
    }

    fun setPitch(pitchValue: Float) {
        val clamped = pitchValue.coerceIn(0.6f, 1.8f)
        _pitch.value = clamped
        tts?.setPitch(clamped)
    }

    fun release() {
        sleepJob?.cancel()
        stop()
        scope.cancel()
        tts?.shutdown()
        tts = null
    }

    private fun advanceOrFinish() {
        chunkCursor++
        if (chunkCursor < pendingChunks.size) {
            speakCurrentChunk()
        } else {
            _isSpeaking.value = false
            onChapterFinished()
        }
    }

    private fun speakCurrentChunk() {
        val chunk = pendingChunks.getOrNull(chunkCursor) ?: return
        if (pluginConfig.isEnabled) {
            playViaPlugin(chunk)
            return
        }
        if (!ready) {
            _isSpeaking.value = false
            return
        }
        tts?.speak(chunk, TextToSpeech.QUEUE_FLUSH, null, "utt_$chunkCursor")
    }

    private fun playViaPlugin(chunk: String) {
        pluginPlayJob?.cancel()
        pluginPlayJob = scope.launch {
            val audioFile = withContext(Dispatchers.IO) {
                runCatching {
                    val payload = TtsPluginConfig.buildPluginRequestJson(
                        chunk,
                        pluginConfig.copy(rate = _speechRate.value, pitch = _pitch.value)
                    )
                    val req = Request.Builder()
                        .url(pluginConfig.endpoint.trim())
                        .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) error("HTTP ${resp.code}")
                        val bytes = resp.body?.bytes() ?: error("Empty TTS audio")
                        val tmp = File(appContext.cacheDir, "tts_plugin_chunk.mp3")
                        tmp.writeBytes(bytes)
                        tmp
                    }
                }.getOrNull()
            }
            if (!_isSpeaking.value) return@launch
            if (audioFile == null) {
                // Fallback to local Android TTS when plugin endpoint fails
                if (ready) {
                    tts?.speak(chunk, TextToSpeech.QUEUE_FLUSH, null, "utt_$chunkCursor")
                } else {
                    _isSpeaking.value = false
                }
                return@launch
            }
            runCatching {
                mediaPlayer?.release()
                mediaPlayer = MediaPlayer().apply {
                    setDataSource(audioFile.absolutePath)
                    setOnCompletionListener {
                        if (_isSpeaking.value) advanceOrFinish()
                    }
                    setOnErrorListener { _, _, _ ->
                        _isSpeaking.value = false
                        true
                    }
                    prepare()
                    start()
                }
            }.onFailure {
                _isSpeaking.value = false
            }
        }
    }

    private fun publishNotification(speaking: Boolean) {
        AudioPlaybackBridge.startOrUpdate(
            appContext,
            AudioNotificationState(
                title = currentTitle,
                subtitle = "TTS 有声朗读 (${String.format(java.util.Locale.ROOT, "%.1fx", _speechRate.value)})",
                isPlaying = speaking
            ),
            object : AudioPlaybackCallbacks {
                override fun onPlay() {}
                override fun onPause() { stop() }
                override fun onSkipPrevious() {
                    if (chunkCursor > 0) {
                        chunkCursor--
                        speakCurrentChunk()
                    }
                }
                override fun onSkipNext() { advanceOrFinish() }
                override fun onStop() { stop() }
            }
        )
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
