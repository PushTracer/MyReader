package com.myreader.feature.reader

import android.content.Context
import android.graphics.Typeface
import androidx.compose.ui.text.font.FontFamily
import java.io.File

data class TextReaderSettingsSnapshot(
    val fontSizeSp: Float = 18.5f,
    val lineHeightMultiplier: Float = 1.75f,
    val horizontalPaddingDp: Float = 22f,
    val useSerif: Boolean = true,
    val paletteIndex: Int = 0,
    val horizontalPaging: Boolean = true,
    val customFontPath: String? = null,
    val scriptMode: ChineseScriptMode = ChineseScriptMode.ORIGINAL,
    val ttsRate: Float = 1.0f,
    val ttsPitch: Float = 1.0f,
    val ttsEnginePackage: String = "",
    val ttsVoiceName: String = "",
    val ttsPluginEndpoint: String = "",
    val ttsPluginVoice: String = "zh-CN-XiaoxiaoNeural"
)

class TextReaderPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("myreader_text_reader_prefs", Context.MODE_PRIVATE)

    fun loadSettings(): TextReaderSettingsSnapshot = TextReaderSettingsSnapshot(
        fontSizeSp = prefs.getFloat("font_size_sp", 18.5f).coerceIn(13f, 32f),
        lineHeightMultiplier = prefs.getFloat("line_height", 1.75f).coerceIn(1.2f, 2.5f),
        horizontalPaddingDp = prefs.getFloat("padding_dp", 22f).coerceIn(10f, 48f),
        useSerif = prefs.getBoolean("use_serif", true),
        paletteIndex = prefs.getInt("palette_index", 0).coerceIn(0, 4),
        horizontalPaging = prefs.getBoolean("horizontal_paging", true),
        customFontPath = prefs.getString("custom_font_path", null)?.takeIf { it.isNotBlank() && File(it).isFile },
        scriptMode = runCatching {
            ChineseScriptMode.valueOf(prefs.getString("script_mode", ChineseScriptMode.ORIGINAL.name)!!)
        }.getOrDefault(ChineseScriptMode.ORIGINAL),
        ttsRate = prefs.getFloat("tts_rate", 1.0f).coerceIn(0.5f, 2.5f),
        ttsPitch = prefs.getFloat("tts_pitch", 1.0f).coerceIn(0.5f, 2.0f),
        ttsEnginePackage = prefs.getString("tts_engine", "").orEmpty(),
        ttsVoiceName = prefs.getString("tts_voice", "").orEmpty(),
        ttsPluginEndpoint = prefs.getString("tts_plugin_endpoint", "").orEmpty(),
        ttsPluginVoice = prefs.getString("tts_plugin_voice", "zh-CN-XiaoxiaoNeural").orEmpty()
    )

    fun saveSettings(s: TextReaderSettingsSnapshot) {
        prefs.edit()
            .putFloat("font_size_sp", s.fontSizeSp)
            .putFloat("line_height", s.lineHeightMultiplier)
            .putFloat("padding_dp", s.horizontalPaddingDp)
            .putBoolean("use_serif", s.useSerif)
            .putInt("palette_index", s.paletteIndex)
            .putBoolean("horizontal_paging", s.horizontalPaging)
            .putString("custom_font_path", s.customFontPath)
            .putString("script_mode", s.scriptMode.name)
            .putFloat("tts_rate", s.ttsRate)
            .putFloat("tts_pitch", s.ttsPitch)
            .putString("tts_engine", s.ttsEnginePackage)
            .putString("tts_voice", s.ttsVoiceName)
            .putString("tts_plugin_endpoint", s.ttsPluginEndpoint)
            .putString("tts_plugin_voice", s.ttsPluginVoice)
            .apply()
    }

    fun loadIntraChapterPosition(itemId: String, chapterIndex: Int): Pair<Int, Int> {
        val savedChap = prefs.getInt("pos_chap_$itemId", -1)
        if (savedChap != chapterIndex) return 0 to 0
        val page = prefs.getInt("pos_page_$itemId", 0).coerceAtLeast(0)
        val scrollY = prefs.getInt("pos_scroll_$itemId", 0).coerceAtLeast(0)
        return page to scrollY
    }

    fun saveIntraChapterPosition(itemId: String, chapterIndex: Int, pageInChapter: Int, scrollOffset: Int) {
        prefs.edit()
            .putInt("pos_chap_$itemId", chapterIndex)
            .putInt("pos_page_$itemId", pageInChapter.coerceAtLeast(0))
            .putInt("pos_scroll_$itemId", scrollOffset.coerceAtLeast(0))
            .apply()
    }

    fun loadChapterRegex(itemId: String): String =
        prefs.getString("regex_$itemId", "").orEmpty()

    fun saveChapterRegex(itemId: String, regex: String) {
        prefs.edit().putString("regex_$itemId", regex).apply()
    }

    companion object {
        fun resolveFontFamily(useSerif: Boolean, customFontPath: String?): FontFamily {
            if (!customFontPath.isNullOrBlank()) {
                val f = File(customFontPath)
                if (f.isFile) {
                    val tf = runCatching { Typeface.createFromFile(f) }.getOrNull()
                    if (tf != null) return FontFamily(tf)
                }
            }
            return if (useSerif) FontFamily.Serif else FontFamily.SansSerif
        }
    }
}
