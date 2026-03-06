package com.jjwake

import android.content.Context
import android.content.SharedPreferences

class SettingsManager(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("jjwake_prefs", Context.MODE_PRIVATE)

    var telegramBotToken: String
        get() = prefs.getString(KEY_BOT_TOKEN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_BOT_TOKEN, value).apply()

    var telegramChatId: String
        get() = prefs.getString(KEY_CHAT_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CHAT_ID, value).apply()

    var detectionThreshold: Float
        get() = prefs.getFloat(KEY_THRESHOLD, DEFAULT_THRESHOLD)
        set(value) = prefs.edit().putFloat(KEY_THRESHOLD, value).apply()

    var recordingDurationSec: Int
        get() = prefs.getInt(KEY_RECORDING_DURATION, DEFAULT_RECORDING_DURATION)
        set(value) = prefs.edit().putInt(KEY_RECORDING_DURATION, value).apply()

    var trainingSampleCount: Int
        get() = prefs.getInt(KEY_SAMPLE_COUNT, 0)
        set(value) = prefs.edit().putInt(KEY_SAMPLE_COUNT, value).apply()

    val isConfigured: Boolean
        get() = telegramBotToken.isNotBlank() && telegramChatId.isNotBlank() && trainingSampleCount >= MIN_TRAINING_SAMPLES

    companion object {
        private const val KEY_BOT_TOKEN = "bot_token"
        private const val KEY_CHAT_ID = "chat_id"
        private const val KEY_THRESHOLD = "threshold"
        private const val KEY_RECORDING_DURATION = "recording_duration"
        private const val KEY_SAMPLE_COUNT = "sample_count"

        const val DEFAULT_THRESHOLD = 0.40f
        const val DEFAULT_RECORDING_DURATION = 10
        const val MIN_TRAINING_SAMPLES = 3
        const val MAX_TRAINING_SAMPLES = 5
    }
}
