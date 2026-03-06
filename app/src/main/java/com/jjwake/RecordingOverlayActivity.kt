package com.jjwake

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton

class RecordingOverlayActivity : AppCompatActivity() {

    private val dismissReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val show = intent.getBooleanExtra(WakeWordService.EXTRA_SHOW_OVERLAY, true)
            if (!show) {
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )

        setContentView(R.layout.activity_recording_overlay)

        findViewById<MaterialButton>(R.id.btnSendNow).setOnClickListener {
            val intent = Intent(this, WakeWordService::class.java).apply {
                action = WakeWordService.ACTION_SEND_NOW
            }
            startService(intent)
            finish()
        }

        findViewById<MaterialButton>(R.id.btnCancel).setOnClickListener {
            val intent = Intent(this, WakeWordService::class.java).apply {
                action = WakeWordService.ACTION_CANCEL_RECORDING
            }
            startService(intent)
            finish()
        }

        val filter = IntentFilter(WakeWordService.BROADCAST_OVERLAY)
        registerReceiver(dismissReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(dismissReceiver)
    }
}
