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
    private lateinit var etBotToken: TextInputEditText
    private lateinit var etChatId: TextInputEditText
    private lateinit var btnSave: MaterialButton
    private lateinit var btnTest: MaterialButton
    private lateinit var tvTrainingStatus: TextView
    private lateinit var btnRecordSample: MaterialButton
    private lateinit var btnClearTraining: MaterialButton
    private lateinit var seekSensitivity: SeekBar
    private lateinit var tvSensitivity: TextView
    private lateinit var seekDuration: SeekBar
    private lateinit var tvDuration: TextView

    private var isServiceRunning = false
    private var isRecordingMessage = false
    private var isRecordingSample = false
    private var detector: WakeWordDetector? = null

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
        etBotToken = findViewById(R.id.etBotToken)
        etChatId = findViewById(R.id.etChatId)
        btnSave = findViewById(R.id.btnSaveSettings)
        btnTest = findViewById(R.id.btnTestTelegram)
        tvTrainingStatus = findViewById(R.id.tvTrainingStatus)
        btnRecordSample = findViewById(R.id.btnRecordSample)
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

        // Save Telegram settings
        btnSave.setOnClickListener {
            settings.telegramBotToken = etBotToken.text.toString().trim()
            settings.telegramChatId = etChatId.text.toString().trim()
            Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
            updateToggleButton()
        }

        // Test Telegram connection
        btnTest.setOnClickListener {
            val token = etBotToken.text.toString().trim()
            val chatId = etChatId.text.toString().trim()
            if (token.isBlank() || chatId.isBlank()) {
                Toast.makeText(this, "Enter bot token and chat ID first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            btnTest.isEnabled = false
            scope.launch {
                val sender = TelegramSender(token, chatId)
                val ok = sender.sendTestMessage()
                btnTest.isEnabled = true
                Toast.makeText(
                    this@MainActivity,
                    if (ok) "Test message sent!" else "Failed - check token and chat ID",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        // Record wake word sample (tap to start, tap again to stop)
        btnRecordSample.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    val count = detector?.getTrainingSampleCount() ?: 0
                    if (count >= SettingsManager.MAX_TRAINING_SAMPLES) {
                        Toast.makeText(this, "Max samples reached. Clear to retrain.", Toast.LENGTH_SHORT).show()
                        return@setOnTouchListener true
                    }
                    btnRecordSample.text = "Recording... (release to stop)"
                    isRecordingSample = true
                    // Start recording in background
                    Thread {
                        val idx = detector?.recordTrainingSample(1500L) ?: -1
                        runOnUiThread {
                            isRecordingSample = false
                            btnRecordSample.text = "Record Wake Word Sample"
                            if (idx >= 0) {
                                settings.trainingSampleCount = idx + 1
                                updateTrainingUI()
                                updateToggleButton()
                                Toast.makeText(this, "Sample ${idx + 1} recorded", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }.start()
                    true
                }
                else -> false
            }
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
                settings.detectionThreshold = sb.progress / 100f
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

    private fun loadSettings() {
        etBotToken.setText(settings.telegramBotToken)
        etChatId.setText(settings.telegramChatId)

        val threshold = (settings.detectionThreshold * 100).toInt()
        seekSensitivity.progress = threshold
        tvSensitivity.text = String.format("%.2f", settings.detectionThreshold)

        val duration = settings.recordingDurationSec
        seekDuration.progress = duration - 5
        tvDuration.text = "${duration}s"
    }

    private fun updateTrainingUI() {
        val count = detector?.getTrainingSampleCount() ?: 0
        tvTrainingStatus.text = when {
            count == 0 -> "No samples recorded"
            count < SettingsManager.MIN_TRAINING_SAMPLES ->
                "$count / ${SettingsManager.MIN_TRAINING_SAMPLES} samples (need ${SettingsManager.MIN_TRAINING_SAMPLES - count} more)"
            else -> "$count samples recorded (ready)"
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
