package com.jjwake

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

class TelegramSender(
    private val botToken: String,
    private val chatId: String
) {
    companion object {
        private const val TAG = "TelegramSender"
        private const val BASE_URL = "https://api.telegram.org/bot"
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /**
     * Sends an OGG voice message file to the configured Telegram chat.
     * Returns true on success.
     */
    suspend fun sendVoiceMessage(audioFile: File): Boolean = withContext(Dispatchers.IO) {
        try {
            val url = "${BASE_URL}${botToken}/sendVoice"

            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId)
                .addFormDataPart(
                    "voice",
                    audioFile.name,
                    audioFile.asRequestBody("audio/ogg".toMediaType())
                )
                .build()

            val request = Request.Builder()
                .url(url)
                .post(body)
                .build()

            val response = client.newCall(request).execute()
            val success = response.isSuccessful
            val responseBody = response.body?.string()

            if (!success) {
                Log.e(TAG, "Telegram API error: $responseBody")
            } else {
                Log.d(TAG, "Voice message sent successfully")
            }

            success
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send voice message", e)
            false
        }
    }

    /**
     * Sends a raw audio file (WAV/PCM) as a document.
     * Fallback if OGG conversion is not available.
     */
    suspend fun sendAudioDocument(audioFile: File): Boolean = withContext(Dispatchers.IO) {
        try {
            val url = "${BASE_URL}${botToken}/sendDocument"

            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId)
                .addFormDataPart(
                    "document",
                    audioFile.name,
                    audioFile.asRequestBody("application/octet-stream".toMediaType())
                )
                .addFormDataPart("caption", "Audio from user")
                .build()

            val request = Request.Builder()
                .url(url)
                .post(body)
                .build()

            val response = client.newCall(request).execute()
            val success = response.isSuccessful

            if (!success) {
                Log.e(TAG, "Telegram API error: ${response.body?.string()}")
            }

            success
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send audio document", e)
            false
        }
    }

    /**
     * Sends a simple test text message to verify the bot token and chat ID.
     */
    suspend fun sendTextMessage(text: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val url = "${BASE_URL}${botToken}/sendMessage"

            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId)
                .addFormDataPart("text", text)
                .build()

            val request = Request.Builder()
                .url(url)
                .post(body)
                .build()

            val response = client.newCall(request).execute()
            response.isSuccessful
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send text message", e)
            false
        }
    }

    suspend fun sendTestMessage(): Boolean = withContext(Dispatchers.IO) {
        try {
            val url = "${BASE_URL}${botToken}/sendMessage"

            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId)
                .addFormDataPart("text", "JJ Wake connected successfully!")
                .build()

            val request = Request.Builder()
                .url(url)
                .post(body)
                .build()

            val response = client.newCall(request).execute()
            response.isSuccessful
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send test message", e)
            false
        }
    }
}
