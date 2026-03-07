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

    var telegramApiId: Int
        get() = prefs.getInt(KEY_API_ID, 0)
        set(value) = prefs.edit().putInt(KEY_API_ID, value).apply()

    var telegramApiHash: String
        get() = prefs.getString(KEY_API_HASH, "") ?: ""
        set(value) = prefs.edit().putString(KEY_API_HASH, value).apply()

    var telegramPhoneNumber: String
        get() = prefs.getString(KEY_PHONE_NUMBER, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PHONE_NUMBER, value).apply()

    var telegramUserChatId: Long
        get() = prefs.getLong(KEY_USER_CHAT_ID, 0L)
        set(value) = prefs.edit().putLong(KEY_USER_CHAT_ID, value).apply()

    var telegramBotUsername: String
        get() = prefs.getString(KEY_BOT_USERNAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_BOT_USERNAME, value).apply()

    val isTdlibConfigured: Boolean
        get() = telegramApiId != 0 && telegramApiHash.isNotBlank() && telegramBotUsername.isNotBlank()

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
        get() = isTdlibConfigured && trainingSampleCount >= MIN_TRAINING_SAMPLES

    companion object {
        private const val KEY_BOT_TOKEN = "bot_token"
        private const val KEY_CHAT_ID = "chat_id"
        private const val KEY_API_ID = "api_id"
        private const val KEY_API_HASH = "api_hash"
        private const val KEY_PHONE_NUMBER = "phone_number"
        private const val KEY_USER_CHAT_ID = "user_chat_id"
        private const val KEY_BOT_USERNAME = "bot_username"
        private const val KEY_THRESHOLD = "threshold"
        private const val KEY_RECORDING_DURATION = "recording_duration"
        private const val KEY_SAMPLE_COUNT = "sample_count"

        const val DEFAULT_THRESHOLD = 0.95f
        const val DEFAULT_RECORDING_DURATION = 10
        const val MIN_TRAINING_SAMPLES = 3
        const val MAX_TRAINING_SAMPLES = 10
    }
}
