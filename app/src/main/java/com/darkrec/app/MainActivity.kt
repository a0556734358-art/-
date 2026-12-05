package com.darkrec.app

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager

class MainActivity : AppCompatActivity() {

    private lateinit var groupIdle: LinearLayout
    private lateinit var groupRecording: LinearLayout
    private lateinit var btnStart: FrameLayout
    private lateinit var btnStop: FrameLayout
    private lateinit var textTimer: TextView
    private lateinit var btnBatterySettings: TextView

    private var isRecording = false

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val recording = intent?.getBooleanExtra(RecordingService.EXTRA_IS_RECORDING, false) ?: false
            val seconds = intent?.getLongExtra(RecordingService.EXTRA_ELAPSED_SECONDS, 0L) ?: 0L
            updateUi(recording, seconds)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val cameraGranted = grants[Manifest.permission.CAMERA] ?: false
        val audioGranted = grants[Manifest.permission.RECORD_AUDIO] ?: false
        if (cameraGranted && audioGranted) {
            beginRecording()
        } else {
            Toast.makeText(this, R.string.perm_denied, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        groupIdle = findViewById(R.id.group_idle)
        groupRecording = findViewById(R.id.group_recording)
        btnStart = findViewById(R.id.btn_start)
        btnStop = findViewById(R.id.btn_stop)
        textTimer = findViewById(R.id.text_timer)
        btnBatterySettings = findViewById(R.id.btn_battery_settings)

        btnStart.setOnClickListener { onStartTapped() }
        btnStop.setOnClickListener { stopRecording() }
        btnBatterySettings.setOnClickListener { requestIgnoreBatteryOptimizations() }
    }

    override fun onStart() {
        super.onStart()
        LocalBroadcastManager.getInstance(this).registerReceiver(
            stateReceiver, IntentFilter(RecordingService.BROADCAST_STATE)
        )
    }

    override fun onStop() {
        LocalBroadcastManager.getInstance(this).unregisterReceiver(stateReceiver)
        super.onStop()
    }

    private fun onStartTapped() {
        val neededPermissions = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            neededPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = neededPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            beginRecording()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun beginRecording() {
        val intent = Intent(this, RecordingService::class.java).apply { action = RecordingService.ACTION_START }
        ContextCompat.startForegroundService(this, intent)
        updateUi(recording = true, seconds = 0)
    }

    private fun stopRecording() {
        val intent = Intent(this, RecordingService::class.java).apply { action = RecordingService.ACTION_STOP }
        startService(intent)
        updateUi(recording = false, seconds = 0)
    }

    private fun updateUi(recording: Boolean, seconds: Long) {
        isRecording = recording
        groupIdle.visibility = if (recording) View.GONE else View.VISIBLE
        groupRecording.visibility = if (recording) View.VISIBLE else View.GONE
        if (recording) {
            val h = seconds / 3600
            val m = (seconds % 3600) / 60
            val s = seconds % 60
            textTimer.text = String.format("%02d:%02d:%02d", h, m, s)
        }
    }

    private fun requestIgnoreBatteryOptimizations() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            try {
                startActivity(intent)
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        } else {
            Toast.makeText(this, "כבר פטור מחיסכון בסוללה", Toast.LENGTH_SHORT).show()
        }
    }
}
