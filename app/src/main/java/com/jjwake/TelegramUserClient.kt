package com.jjwake

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

class TelegramUserClient(private val context: Context) {

    companion object {
        private const val TAG = "TelegramUserClient"
        private var instance: TelegramUserClient? = null

        fun getInstance(context: Context): TelegramUserClient {
            return instance ?: TelegramUserClient(context.applicationContext).also { instance = it }
        }
    }

    private var clientPtr: Long = 0
    private val requestIdCounter = AtomicLong(1)
    private val pendingRequests = ConcurrentHashMap<String, (JSONObject) -> Unit>()
    private val isRunning = AtomicBoolean(false)
    private var receiveThread: Thread? = null
    private var savedApiId: Int = 0
    private var savedApiHash: String = ""

    // Track pending message sends: local message ID -> callback
    private val pendingSends = ConcurrentHashMap<Long, (Boolean) -> Unit>()

    // Auth state
    @Volatile var authState: String = "unknown"
        private set
    @Volatile var isAuthorized: Boolean = false
        private set

    // Callbacks for auth flow (UI sets these)
    var onAuthStateChanged: ((String) -> Unit)? = null

    fun start(apiId: Int, apiHash: String) {
        savedApiId = apiId
        savedApiHash = apiHash

        if (isRunning.getAndSet(true)) return

        clientPtr = JsonClient.td_json_client_create()
        if (clientPtr == 0L) {
            Log.e(TAG, "Failed to create TDLib client")
            isRunning.set(false)
            return
        }

        Log.d(TAG, "TDLib client created (ptr=$clientPtr)")

        // Start receive loop
        receiveThread = Thread {
            while (isRunning.get() && clientPtr != 0L) {
                val response = JsonClient.td_json_client_receive(clientPtr, 1.0) ?: continue
                handleResponse(response)
            }
        }.apply {
            isDaemon = true
            name = "TDLib-Receive"
            start()
        }
    }

    fun stop() {
        isRunning.set(false)
        if (clientPtr != 0L) {
            JsonClient.td_json_client_destroy(clientPtr)
            clientPtr = 0
        }
        receiveThread?.join(2000)
        receiveThread = null
        isAuthorized = false
        authState = "closed"
    }

    private fun handleResponse(json: String) {
        try {
            val obj = JSONObject(json)
            val type = obj.optString("@type", "")

            // Check if this is a response to a pending request
            val extra = obj.optString("@extra", "")
            if (extra.isNotEmpty()) {
                pendingRequests.remove(extra)?.invoke(obj)
            }

            // Handle updates
            when (type) {
                "updateAuthorizationState" -> {
                    val state = obj.getJSONObject("authorization_state")
                    handleAuthState(state)
                }
                "updateMessageSendSucceeded" -> {
                    val oldId = obj.optLong("old_message_id")
                    Log.d(TAG, "Message send succeeded (oldId=$oldId)")
                    pendingSends.remove(oldId)?.invoke(true)
                }
                "updateMessageSendFailed" -> {
                    val oldId = obj.optLong("old_message_id")
                    val error = obj.optJSONObject("error")
                    Log.e(TAG, "Message send failed (oldId=$oldId): ${error?.optString("message")}")
                    pendingSends.remove(oldId)?.invoke(false)
                }
                "error" -> {
                    Log.e(TAG, "TDLib error: ${obj.optString("message")} (code=${obj.optInt("code")})")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling response: $json", e)
        }
    }

    private fun handleAuthState(state: JSONObject) {
        val type = state.optString("@type", "")
        Log.d(TAG, "Auth state: $type")
        authState = type

        when (type) {
            "authorizationStateWaitTdlibParameters" -> {
                // Send parameters
                val dbDir = File(context.filesDir, "tdlib").absolutePath
                val params = JSONObject().apply {
                    put("@type", "setTdlibParameters")
                    put("database_directory", dbDir)
                    put("use_message_database", true)
                    put("use_secret_chats", false)
                    put("api_id", savedApiId)
                    put("api_hash", savedApiHash)
                    put("system_language_code", "en")
                    put("device_model", "Android")
                    put("application_version", "1.0")
                }
                JsonClient.td_json_client_send(clientPtr, params.toString())
                onAuthStateChanged?.invoke("waitParameters")
            }
            "authorizationStateWaitPhoneNumber" -> {
                onAuthStateChanged?.invoke("waitPhoneNumber")
            }
            "authorizationStateWaitCode" -> {
                onAuthStateChanged?.invoke("waitCode")
            }
            "authorizationStateWaitPassword" -> {
                onAuthStateChanged?.invoke("waitPassword")
            }
            "authorizationStateReady" -> {
                isAuthorized = true
                Log.d(TAG, "Authorization complete!")
                // Load chat list so TDLib knows about our chats
                val loadChats = JSONObject().apply {
                    put("@type", "loadChats")
                    put("limit", 100)
                }
                JsonClient.td_json_client_send(clientPtr, loadChats.toString())
                onAuthStateChanged?.invoke("ready")
            }
            "authorizationStateClosed" -> {
                isAuthorized = false
                isRunning.set(false)
                onAuthStateChanged?.invoke("closed")
            }
        }
    }

    fun sendPhoneNumber(phone: String) {
        if (clientPtr == 0L) return
        Log.d(TAG, "Sending phone number...")
        val req = JSONObject().apply {
            put("@type", "setAuthenticationPhoneNumber")
            put("phone_number", phone)
        }
        JsonClient.td_json_client_send(clientPtr, req.toString())
    }

    fun sendAuthCode(code: String) {
        if (clientPtr == 0L) return
        Log.d(TAG, "Sending auth code...")
        val req = JSONObject().apply {
            put("@type", "checkAuthenticationCode")
            put("code", code)
        }
        JsonClient.td_json_client_send(clientPtr, req.toString())
    }

    fun sendPassword(password: String) {
        if (clientPtr == 0L) return
        val req = JSONObject().apply {
            put("@type", "checkAuthenticationPassword")
            put("password", password)
        }
        JsonClient.td_json_client_send(clientPtr, req.toString())
    }

    /**
     * Ensures a private chat with the given user ID is created/opened in TDLib.
     * Returns the chat ID on success, or null on failure.
     */
    private suspend fun createPrivateChat(userId: Long): Long? {
        if (clientPtr == 0L) return null

        val requestId = "req_${requestIdCounter.getAndIncrement()}"
        val result = suspendCancellableCoroutine<Long?> { cont ->
            pendingRequests[requestId] = { response ->
                val type = response.optString("@type", "")
                if (type == "chat") {
                    val tdChatId = response.optLong("id")
                    Log.d(TAG, "Private chat created/opened: $tdChatId")
                    cont.resume(tdChatId)
                } else {
                    Log.e(TAG, "createPrivateChat error: ${response.optString("message", type)}")
                    cont.resume(null)
                }
            }

            val req = JSONObject().apply {
                put("@type", "createPrivateChat")
                put("user_id", userId)
                put("@extra", requestId)
            }
            JsonClient.td_json_client_send(clientPtr, req.toString())

            cont.invokeOnCancellation { pendingRequests.remove(requestId) }
        }

        return result
    }

    /**
     * Searches for a public chat by username and returns the chat ID.
     */
    private suspend fun searchPublicChat(username: String): Long? {
        if (clientPtr == 0L) return null

        val requestId = "req_${requestIdCounter.getAndIncrement()}"
        return suspendCancellableCoroutine { cont ->
            pendingRequests[requestId] = { response ->
                val type = response.optString("@type", "")
                if (type == "chat") {
                    val tdChatId = response.optLong("id")
                    Log.d(TAG, "Found public chat '$username': $tdChatId")
                    cont.resume(tdChatId)
                } else {
                    Log.e(TAG, "searchPublicChat error: ${response.optString("message", type)}")
                    cont.resume(null)
                }
            }

            val req = JSONObject().apply {
                put("@type", "searchPublicChat")
                put("username", username)
                put("@extra", requestId)
            }
            JsonClient.td_json_client_send(clientPtr, req.toString())

            cont.invokeOnCancellation { pendingRequests.remove(requestId) }
        }
    }

    var botUsername: String = ""

    suspend fun sendDocument(filePath: String, caption: String): Boolean =
        withContext(Dispatchers.IO) {
            if (clientPtr == 0L || !isAuthorized) {
                Log.e(TAG, "Client not ready (ptr=$clientPtr, auth=$isAuthorized)")
                return@withContext false
            }

            try {
                // Resolve bot chat via username search
                if (botUsername.isBlank()) {
                    Log.e(TAG, "Bot username not set")
                    return@withContext false
                }
                val tdChatId = searchPublicChat(botUsername)
                if (tdChatId == null) {
                    Log.e(TAG, "Failed to find chat for @$botUsername")
                    return@withContext false
                }

                val requestId = "req_${requestIdCounter.getAndIncrement()}"

                // Step 1: Send the message request and get the local message ID
                val localMessageId = suspendCancellableCoroutine<Long> { cont ->
                    pendingRequests[requestId] = { response ->
                        val type = response.optString("@type", "")
                        if (type == "message") {
                            val msgId = response.optLong("id")
                            Log.d(TAG, "Message queued with local id=$msgId")
                            cont.resume(msgId)
                        } else {
                            Log.e(TAG, "sendDocument error: ${response.optString("message", type)}")
                            cont.resume(-1L)
                        }
                    }

                    val req = JSONObject().apply {
                        put("@type", "sendMessage")
                        put("chat_id", tdChatId)
                        put("input_message_content", JSONObject().apply {
                            put("@type", "inputMessageDocument")
                            put("document", JSONObject().apply {
                                put("@type", "inputFileLocal")
                                put("path", filePath)
                            })
                            put("caption", JSONObject().apply {
                                put("@type", "formattedText")
                                put("text", caption)
                            })
                        })
                        put("@extra", requestId)
                    }
                    Log.d(TAG, "Sending document to chat $tdChatId (@$botUsername): $filePath")
                    JsonClient.td_json_client_send(clientPtr, req.toString())

                    cont.invokeOnCancellation {
                        pendingRequests.remove(requestId)
                    }
                }

                if (localMessageId < 0) return@withContext false

                // Step 2: Wait for the actual upload to complete
                val uploadResult = suspendCancellableCoroutine<Boolean> { cont ->
                    pendingSends[localMessageId] = { success ->
                        cont.resume(success)
                    }
                    cont.invokeOnCancellation {
                        pendingSends.remove(localMessageId)
                    }
                }

                if (uploadResult) {
                    Log.d(TAG, "Document uploaded and sent successfully")
                } else {
                    Log.e(TAG, "Document upload failed")
                }
                uploadResult
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send document", e)
                false
            }
        }

    fun logOut() {
        if (clientPtr == 0L) return
        val req = JSONObject().apply {
            put("@type", "logOut")
        }
        JsonClient.td_json_client_send(clientPtr, req.toString())
    }
}
