package com.dsh.meetingnotes.data

import android.content.Context
import android.content.SharedPreferences

/**
 * 本机偏好设置。API Key 只写在本机的 SharedPreferences 里，
 * 除了直连 DeepSeek 之外不会被发到任何地方。
 */
class AppPrefs(context: Context) {

    private val sp: SharedPreferences =
        context.getSharedPreferences("meeting_notes_prefs", Context.MODE_PRIVATE)

    var apiKey: String
        get() = sp.getString(KEY_API_KEY, "") ?: ""
        set(value) = sp.edit().putString(KEY_API_KEY, value.trim()).apply()

    var model: String
        get() = sp.getString(KEY_MODEL, DEFAULT_MODEL) ?: DEFAULT_MODEL
        set(value) = sp.edit().putString(KEY_MODEL, value).apply()

    /** BCP-47 语言标签，例如 zh-CN / en-US */
    var languageTag: String
        get() = sp.getString(KEY_LANGUAGE, "zh-CN") ?: "zh-CN"
        set(value) = sp.edit().putString(KEY_LANGUAGE, value).apply()

    /** 请求离线识别（仅 Android 12+ 且设备支持时生效） */
    var preferOffline: Boolean
        get() = sp.getBoolean(KEY_OFFLINE, false)
        set(value) = sp.edit().putBoolean(KEY_OFFLINE, value).apply()

    /** 自动断句重启的静音间隔，越短越跟得上，但更容易切碎词 */
    var silenceRestartMs: Long
        get() = sp.getLong(KEY_SILENCE, 1200L)
        set(value) = sp.edit().putLong(KEY_SILENCE, value).apply()

    /** 识别引擎：system=手机系统语音服务；sherpa=内置离线引擎（教室远场推荐） */
    var asrEngine: String
        get() = sp.getString(KEY_ASR_ENGINE, ASR_ENGINE_SYSTEM) ?: ASR_ENGINE_SYSTEM
        set(value) = sp.edit().putString(KEY_ASR_ENGINE, value).apply()

    companion object {
        private const val KEY_API_KEY = "deepseek_api_key"
        private const val KEY_MODEL = "deepseek_model"
        private const val KEY_LANGUAGE = "language_tag"
        private const val KEY_OFFLINE = "prefer_offline"
        private const val KEY_SILENCE = "silence_restart_ms"
        private const val KEY_ASR_ENGINE = "asr_engine"

        const val ASR_ENGINE_SYSTEM = "system"
        const val ASR_ENGINE_SHERPA = "sherpa"

        /** 引擎标识 -> 界面显示名 */
        val ASR_ENGINES: List<Pair<String, String>> = listOf(
            ASR_ENGINE_SYSTEM to "系统引擎（随手机厂商，联网质量好）",
            ASR_ENGINE_SHERPA to "sherpa-onnx 离线引擎（教室推荐，全离线）"
        )

        /** 实测 deepseek-chat 最稳，性价比也最好 */
        const val DEFAULT_MODEL = "deepseek-chat"

        val MODELS = listOf("deepseek-chat", "deepseek-reasoner")

        /** 语言标签 -> 界面显示名 */
        val LANGUAGES: List<Pair<String, String>> = listOf(
            "zh-CN" to "普通话（简体）",
            "zh-TW" to "普通话（繁体）",
            "yue-Hant-HK" to "粤语",
            "en-US" to "英语（美式）",
            "en-GB" to "英语（英式）",
            "ja-JP" to "日语",
            "ko-KR" to "韩语"
        )
    }
}
