package com.jjwake

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var settings: SettingsManager
    private val scope = CoroutineScope(Dispatchers.Main + Job())

    private lateinit var tvStatus: TextView
    private lateinit var btnToggle: MaterialButton
    private lateinit var tvAuthStatus: TextView
    private lateinit var etApiId: TextInputEditText
    private lateinit var etApiHash: TextInputEditText
    private lateinit var etPhoneNumber: TextInputEditText
    private lateinit var etBotUsername: TextInputEditText
    private lateinit var btnLogin: MaterialButton
    private lateinit var btnLogout: MaterialButton
    private lateinit var tvTrainingStatus: TextView
    private lateinit var btnRecordSample: MaterialButton
    private lateinit var btnRecordBackground: MaterialButton
    private lateinit var btnClearTraining: MaterialButton
    private lateinit var seekSensitivity: SeekBar
    private lateinit var tvSensitivity: TextView
    private lateinit var seekDuration: SeekBar
    private lateinit var tvDuration: TextView

    private var isServiceRunning = false
    private var isRecordingMessage = false
    private var isRecordingSample = false
    private var detector: WakeWordDetector? = null
    private var tdClient: TelegramUserClient? = null

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val state = intent.getStringExtra(WakeWordService.EXTRA_STATE) ?: return
            val message = intent.getStringExtra(WakeWordService.EXTRA_MESSAGE)
            updateStatusUI(state, message)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        settings = SettingsManager(this)
        detector = WakeWordDetector(this)

        bindViews()
        loadSettings()
        updateTrainingUI()
        requestPermissions()
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(WakeWordService.BROADCAST_STATE)
        registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(stateReceiver)
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun bindViews() {
        tvStatus = findViewById(R.id.tvStatus)
        btnToggle = findViewById(R.id.btnToggleService)
        tvAuthStatus = findViewById(R.id.tvAuthStatus)
        etApiId = findViewById(R.id.etApiId)
        etApiHash = findViewById(R.id.etApiHash)
        etPhoneNumber = findViewById(R.id.etPhoneNumber)
        etBotUsername = findViewById(R.id.etBotUsername)
        btnLogin = findViewById(R.id.btnLogin)
        btnLogout = findViewById(R.id.btnLogout)
        tvTrainingStatus = findViewById(R.id.tvTrainingStatus)
        btnRecordSample = findViewById(R.id.btnRecordSample)
        btnRecordBackground = findViewById(R.id.btnRecordBackground)
        btnClearTraining = findViewById(R.id.btnClearTraining)
        seekSensitivity = findViewById(R.id.seekSensitivity)
        tvSensitivity = findViewById(R.id.tvSensitivity)
        seekDuration = findViewById(R.id.seekDuration)
        tvDuration = findViewById(R.id.tvDuration)

        // Service toggle
        btnToggle.setOnClickListener {
            if (isRecordingMessage) {
                cancelRecording()
            } else if (isServiceRunning) {
                stopWakeService()
            } else {
                startWakeService()
            }
        }

        // Login
        btnLogin.setOnClickListener {
            val apiIdStr = etApiId.text.toString().trim()
            val apiHash = etApiHash.text.toString().trim()
            val phone = etPhoneNumber.text.toString().trim()
            val botUsername = etBotUsername.text.toString().trim().removePrefix("@")

            if (apiIdStr.isBlank() || apiHash.isBlank() || phone.isBlank() || botUsername.isBlank()) {
                Toast.makeText(this, "Fill in all fields", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val apiId = apiIdStr.toIntOrNull()
            if (apiId == null || apiId == 0) {
                Toast.makeText(this, "Invalid API ID", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            // Save settings
            settings.telegramApiId = apiId
            settings.telegramApiHash = apiHash
            settings.telegramPhoneNumber = phone
            settings.telegramBotUsername = botUsername

            startTdlibAuth(apiId, apiHash, phone)
        }

        // Logout
        btnLogout.setOnClickListener {
            tdClient?.logOut()
            tvAuthStatus.text = "Logged out"
            btnLogout.visibility = View.GONE
        }

        // Record wake word sample
        btnRecordSample.setOnClickListener {
            val count = detector?.getTrainingSampleCount() ?: 0
            if (count >= SettingsManager.MAX_TRAINING_SAMPLES) {
                Toast.makeText(this, "Max samples reached. Clear to retrain.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (isRecordingSample) return@setOnClickListener
            btnRecordSample.text = "Recording..."
            btnRecordSample.isEnabled = false
            isRecordingSample = true
            Thread {
                val idx = detector?.recordTrainingSample(1500L) ?: -1
                runOnUiThread {
                    isRecordingSample = false
                    btnRecordSample.isEnabled = true
                    btnRecordSample.text = "Record Wake Word Sample"
                    if (idx >= 0) {
                        settings.trainingSampleCount = idx + 1
                        updateTrainingUI()
                        updateToggleButton()
                        Toast.makeText(this, "Sample ${idx + 1} recorded", Toast.LENGTH_SHORT).show()
                    }
                }
            }.start()
        }

        // Record background noise
        btnRecordBackground.setOnClickListener {
            if (isRecordingSample) return@setOnClickListener
            btnRecordBackground.text = "Recording..."
            btnRecordBackground.isEnabled = false
            isRecordingSample = true
            Thread {
                val idx = detector?.recordBackgroundSample(1500L) ?: -1
                runOnUiThread {
                    isRecordingSample = false
                    btnRecordBackground.isEnabled = true
                    btnRecordBackground.text = "Record Background Noise"
                    if (idx >= 0) {
                        updateTrainingUI()
                        Toast.makeText(this, "Background sample ${idx + 1} recorded", Toast.LENGTH_SHORT).show()
                    }
                }
            }.start()
        }

        // Clear training data
        btnClearTraining.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Clear Training Data")
                .setMessage("Delete all wake word samples? You will need to retrain.")
                .setPositiveButton("Clear") { _, _ ->
                    detector?.clearTrainingData()
                    settings.trainingSampleCount = 0
                    updateTrainingUI()
                    updateToggleButton()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        // Sensitivity slider
        seekSensitivity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                val value = progress / 100f
                tvSensitivity.text = String.format("%.2f", value)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {
                val value = sb.progress / 100f
                settings.detectionThreshold = value
                // Update running service
                val intent = Intent(this@MainActivity, WakeWordService::class.java).apply {
                    action = WakeWordService.ACTION_UPDATE_THRESHOLD
                    putExtra(WakeWordService.EXTRA_THRESHOLD, value)
                }
                startService(intent)
            }
        })

        // Duration slider (5-60 seconds)
        seekDuration.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                val seconds = progress + 5
                tvDuration.text = "${seconds}s"
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {
                settings.recordingDurationSec = sb.progress + 5
            }
        })
    }

    private fun setupAuthCallbacks(client: TelegramUserClient, phone: String? = null) {
        client.onAuthStateChanged = { state ->
            runOnUiThread {
                when (state) {
                    "waitPhoneNumber" -> {
                        if (phone != null) {
                            tvAuthStatus.text = "Sending phone number..."
                            client.sendPhoneNumber(phone)
                        } else {
                            tvAuthStatus.text = "Not logged in"
                            btnLogin.isEnabled = true
                        }
                    }
                    "waitCode" -> {
                        tvAuthStatus.text = "Waiting for OTP code..."
                        showCodeDialog(client)
                    }
                    "waitPassword" -> {
                        tvAuthStatus.text = "Waiting for 2FA password..."
                        showPasswordDialog(client)
                    }
                    "ready" -> {
                        tvAuthStatus.text = "Logged in"
                        btnLogin.isEnabled = true
                        btnLogout.visibility = View.VISIBLE
                        updateToggleButton()
                        if (phone != null) {
                            Toast.makeText(this, "Telegram login successful!", Toast.LENGTH_SHORT).show()
                        }
                    }
                    "closed" -> {
                        tvAuthStatus.text = "Not logged in"
                        btnLogin.isEnabled = true
                        btnLogout.visibility = View.GONE
                        updateToggleButton()
                    }
                    "waitParameters" -> {
                        tvAuthStatus.text = "Initializing..."
                    }
                }
            }
        }
    }

    private fun startTdlibAuth(apiId: Int, apiHash: String, phone: String) {
        btnLogin.isEnabled = false
        tvAuthStatus.text = "Connecting..."

        val client = TelegramUserClient.getInstance(this)
        tdClient = client

        setupAuthCallbacks(client, phone)

        // If already running and waiting for phone, just send it
        if (client.authState == "authorizationStateWaitPhoneNumber") {
            tvAuthStatus.text = "Sending phone number..."
            client.sendPhoneNumber(phone)
        } else {
            client.start(apiId, apiHash)
        }
    }

    private fun showCodeDialog(client: TelegramUserClient) {
        val input = EditText(this).apply {
            hint = "Enter code from Telegram"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }

        AlertDialog.Builder(this)
            .setTitle("Verification Code")
            .setMessage("Enter the code sent to your Telegram app")
            .setView(input)
            .setCancelable(false)
            .setPositiveButton("Submit") { _, _ ->
                val code = input.text.toString().trim()
                if (code.isNotBlank()) {
                    tvAuthStatus.text = "Verifying code..."
                    client.sendAuthCode(code)
                }
            }
            .setNegativeButton("Cancel") { _, _ ->
                btnLogin.isEnabled = true
                tvAuthStatus.text = "Login cancelled"
            }
            .show()
    }

    private fun showPasswordDialog(client: TelegramUserClient) {
        val input = EditText(this).apply {
            hint = "Enter 2FA password"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }

        AlertDialog.Builder(this)
            .setTitle("Two-Factor Authentication")
            .setMessage("Enter your 2FA password")
            .setView(input)
            .setCancelable(false)
            .setPositiveButton("Submit") { _, _ ->
                val password = input.text.toString()
                if (password.isNotBlank()) {
                    tvAuthStatus.text = "Verifying password..."
                    client.sendPassword(password)
                }
            }
            .setNegativeButton("Cancel") { _, _ ->
                btnLogin.isEnabled = true
                tvAuthStatus.text = "Login cancelled"
            }
            .show()
    }

    private fun loadSettings() {
        etApiId.setText(if (settings.telegramApiId != 0) settings.telegramApiId.toString() else "")
        etApiHash.setText(settings.telegramApiHash)
        etPhoneNumber.setText(settings.telegramPhoneNumber)
        etBotUsername.setText(settings.telegramBotUsername)

        val threshold = (settings.detectionThreshold * 100).toInt()
        seekSensitivity.progress = threshold
        tvSensitivity.text = String.format("%.2f", settings.detectionThreshold)

        val duration = settings.recordingDurationSec
        seekDuration.progress = duration - 5
        tvDuration.text = "${duration}s"

        // Try to restore previous TDLib session (no phone = won't auto-login)
        if (settings.telegramApiId != 0 && settings.telegramApiHash.isNotBlank()) {
            tvAuthStatus.text = "Connecting..."
            val client = TelegramUserClient.getInstance(this)
            tdClient = client
            setupAuthCallbacks(client, null)
            client.start(settings.telegramApiId, settings.telegramApiHash)
        }
    }

    private fun updateTrainingUI() {
        val count = detector?.getTrainingSampleCount() ?: 0
        val bgCount = detector?.getBackgroundSampleCount() ?: 0
        val bgText = if (bgCount > 0) " | $bgCount background" else ""
        tvTrainingStatus.text = when {
            count == 0 -> "No samples recorded"
            count < SettingsManager.MIN_TRAINING_SAMPLES ->
                "$count / ${SettingsManager.MIN_TRAINING_SAMPLES} wake word samples (need ${SettingsManager.MIN_TRAINING_SAMPLES - count} more)$bgText"
            else -> "$count wake word samples$bgText (ready)"
        }
    }

    private fun updateToggleButton() {
        if (isRecordingMessage) {
            btnToggle.isEnabled = true
            btnToggle.text = "Cancel Recording"
        } else {
            btnToggle.isEnabled = settings.isConfigured
            btnToggle.text = if (isServiceRunning) "Stop Listening" else "Start Listening"
        }
    }

    private fun updateStatusUI(state: String, message: String?) {
        when (state) {
            WakeWordService.STATE_LISTENING -> {
                isServiceRunning = true
                isRecordingMessage = false
                tvStatus.text = message ?: "Listening for wake word..."
            }
            WakeWordService.STATE_RECORDING -> {
                isServiceRunning = true
                isRecordingMessage = true
                tvStatus.text = "Recording message..."
            }
            WakeWordService.STATE_SENDING -> {
                isRecordingMessage = false
                tvStatus.text = "Sending to Telegram..."
            }
            WakeWordService.STATE_STOPPED -> {
                isServiceRunning = false
                isRecordingMessage = false
                tvStatus.text = "Stopped"
            }
            WakeWordService.STATE_ERROR -> {
                tvStatus.text = "Error: ${message ?: "unknown"}"
            }
        }
        updateToggleButton()
    }

    private fun startWakeService() {
        val intent = Intent(this, WakeWordService::class.java).apply {
            action = WakeWordService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
        isServiceRunning = true
        updateToggleButton()
    }

    private fun stopWakeService() {
        val intent = Intent(this, WakeWordService::class.java).apply {
            action = WakeWordService.ACTION_STOP
        }
        startService(intent)
        isServiceRunning = false
        updateToggleButton()
    }

    private fun cancelRecording() {
        val intent = Intent(this, WakeWordService::class.java).apply {
            action = WakeWordService.ACTION_CANCEL_RECORDING
        }
        startService(intent)
    }

    // --- Permissions ---

    private fun requestPermissions() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val needed = perms.filter {
            ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 100)
        } else {
            updateToggleButton()
        }

        // Request "Display over other apps" permission
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100) {
            if (grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                updateToggleButton()
            } else {
                Toast.makeText(this, "Microphone permission is required", Toast.LENGTH_LONG).show()
            }
        }
    }
}
