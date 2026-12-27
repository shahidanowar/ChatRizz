package com.chatrizz.app.data

import android.content.Context
import android.content.SharedPreferences

class PrefsManager(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var groqApiKey: String
        get() = prefs.getString(KEY_API_KEY, "").orEmpty().trim()
        set(value) = prefs.edit().putString(KEY_API_KEY, value.trim()).apply()

    var model: String
        get() = prefs.getString(KEY_MODEL, DEFAULT_MODEL).orEmpty().ifBlank { DEFAULT_MODEL }
        set(value) = prefs.edit().putString(KEY_MODEL, value.trim().ifBlank { DEFAULT_MODEL }).apply()

    var selectedThemeId: String
        get() = prefs.getString(KEY_THEME_ID, "flirty").orEmpty().ifBlank { "flirty" }
        set(value) = prefs.edit().putString(KEY_THEME_ID, value).apply()

    var customThemePrompt: String
        get() = prefs.getString(KEY_CUSTOM_PROMPT, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_CUSTOM_PROMPT, value.trim()).apply()

    var globalTonePrompt: String
        get() = prefs.getString(KEY_GLOBAL_TONE_PROMPT, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_GLOBAL_TONE_PROMPT, value.trim()).apply()

    var toneOverridesTheme: Boolean
        get() = prefs.getBoolean(KEY_TONE_OVERRIDES_THEME, false)
        set(value) = prefs.edit().putBoolean(KEY_TONE_OVERRIDES_THEME, value).apply()

    var replyCount: Int
        get() = prefs.getInt(KEY_REPLY_COUNT, 3).coerceIn(2, 5)
        set(value) = prefs.edit().putInt(KEY_REPLY_COUNT, value.coerceIn(2, 5)).apply()

    var shortReplies: Boolean
        get() = prefs.getBoolean(KEY_SHORT_REPLIES, true)
        set(value) = prefs.edit().putBoolean(KEY_SHORT_REPLIES, value).apply()

    var useLowercase: Boolean
        get() = prefs.getBoolean(KEY_LOWERCASE, false)
        set(value) = prefs.edit().putBoolean(KEY_LOWERCASE, value).apply()

    var useEmojis: Boolean
        get() = prefs.getBoolean(KEY_EMOJIS, false)
        set(value) = prefs.edit().putBoolean(KEY_EMOJIS, value).apply()

    var autoPasteEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_PASTE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_PASTE, value).apply()

    var overlayEnabled: Boolean
        get() = prefs.getBoolean(KEY_OVERLAY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_OVERLAY_ENABLED, value).apply()

    var bubbleDismissedUntilAppOpen: Boolean
        get() = prefs.getBoolean(KEY_BUBBLE_DISMISSED, false)
        set(value) = prefs.edit().putBoolean(KEY_BUBBLE_DISMISSED, value).apply()

    var bubbleX: Int
        get() = prefs.getInt(KEY_BUBBLE_X, -1)
        set(value) = prefs.edit().putInt(KEY_BUBBLE_X, value).apply()

    var bubbleY: Int
        get() = prefs.getInt(KEY_BUBBLE_Y, -1)
        set(value) = prefs.edit().putInt(KEY_BUBBLE_Y, value).apply()

    fun getActiveTheme(): ReplyTheme = ReplyThemes.findById(selectedThemeId)

    companion object {
        private const val PREFS_NAME = "chatrizz_prefs"
        private const val KEY_API_KEY = "groq_api_key"
        private const val KEY_MODEL = "groq_model"
        private const val KEY_THEME_ID = "theme_id"
        private const val KEY_CUSTOM_PROMPT = "custom_theme_prompt"
        private const val KEY_GLOBAL_TONE_PROMPT = "global_tone_prompt"
        private const val KEY_TONE_OVERRIDES_THEME = "tone_overrides_theme"
        private const val KEY_REPLY_COUNT = "reply_count"
        private const val KEY_SHORT_REPLIES = "short_replies"
        private const val KEY_LOWERCASE = "use_lowercase"
        private const val KEY_EMOJIS = "use_emojis"
        private const val KEY_AUTO_PASTE = "auto_paste"
        private const val KEY_OVERLAY_ENABLED = "overlay_enabled"
        private const val KEY_BUBBLE_DISMISSED = "bubble_dismissed_until_app_open"
        private const val KEY_BUBBLE_X = "bubble_x"
        private const val KEY_BUBBLE_Y = "bubble_y"

        const val DEFAULT_MODEL = "llama-3.3-70b-versatile"
    }
}
