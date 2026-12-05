package com.darkrec.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.PendingRecording
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Foreground service that records continuous video in rolling segments.
 * Keeps running while the screen is off, as required by Android a
 * persistent, visible notification stays up the whole time.
 */
class RecordingService : LifecycleService() {

    companion object {
        const val ACTION_START = "com.darkrec.app.action.START"
        const val ACTION_STOP = "com.darkrec.app.action.STOP"
        const val BROADCAST_STATE = "com.darkrec.app.RECORDING_STATE"
        const val EXTRA_IS_RECORDING = "extra_is_recording"
        const val EXTRA_ELAPSED_SECONDS = "extra_elapsed_seconds"

        private const val CHANNEL_ID = "darkrec_recording_channel"
        private const val NOTIF_ID = 42
        private const val SEGMENT_MILLIS = 10 * 60 * 1000L // 10 minute rolling segments
        private const val TAG = "RecordingService"
    }

    private var cameraProvider: ProcessCameraProvider? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var timerJob: Job? = null
    private var elapsedSeconds = 0L
    private var segmentJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_START -> startRecordingFlow()
            ACTION_STOP -> stopRecordingFlow()
        }
        return START_STICKY
    }

    private fun startRecordingFlow() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }

        acquireWakeLock()
        elapsedSeconds = 0
        openCameraAndRecord()
        startTimer()
    }

    private fun stopRecordingFlow() {
        timerJob?.cancel()
        segmentJob?.cancel()
        activeRecording?.stop()
        activeRecording = null
        cameraProvider?.unbindAll()
        releaseWakeLock()
        broadcastState(isRecording = false)
        stopForeground(true)
        stopSelf()
    }

    private fun openCameraAndRecord() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider

                val qualitySelector = QualitySelector.from(Quality.HD)
                val recorder = Recorder.Builder()
                    .setQualitySelector(qualitySelector)
                    .build()
                val capture = VideoCapture.withOutput(recorder)
                videoCapture = capture

                provider.unbindAll()
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    capture
                )

                startNewSegment()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start camera", e)
                stopRecordingFlow()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @Suppress("MissingPermission")
    private fun startNewSegment() {
        val capture = videoCapture ?: return

        val fileName = "REC_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val dir = getExternalFilesDir("Movies")
        if (dir != null && !dir.exists()) dir.mkdirs()
        val outputFile = java.io.File(dir, fileName)
        val outputOptions = FileOutputOptions.Builder(outputFile).build()

        val hasAudioPermission = ActivityCompat.checkSelfPermission(
            this, android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

        var pending: PendingRecording = capture.output.prepareRecording(this, outputOptions)
        if (hasAudioPermission) {
            pending = pending.withAudioEnabled()
        }

        activeRecording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    broadcastState(isRecording = true)
                    scheduleSegmentRotation()
                }
                is VideoRecordEvent.Finalize -> {
                    if (event.hasError()) {
                        Log.e(TAG, "Segment finalize error: ${event.error}")
                    }
                }
                else -> Unit
            }
        }
    }

    private fun scheduleSegmentRotation() {
        segmentJob?.cancel()
        segmentJob = lifecycleScope.launch {
            delay(SEGMENT_MILLIS)
            // close current segment and immediately open the next one
            activeRecording?.stop()
            activeRecording = null
            if (cameraProvider != null) {
                startNewSegment()
            }
        }
    }

    private fun startTimer() {
        timerJob?.cancel()
        timerJob = lifecycleScope.launch {
            while (true) {
                delay(1000)
                elapsedSeconds += 1
                broadcastState(isRecording = true)
            }
        }
    }

    private fun broadcastState(isRecording: Boolean) {
        val intent = Intent(BROADCAST_STATE).apply {
            putExtra(EXTRA_IS_RECORDING, isRecording)
            putExtra(EXTRA_ELAPSED_SECONDS, elapsedSeconds)
        }
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, RecordingService::class.java).apply { action = ACTION_STOP }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openAppIntent = Intent(this, MainActivity::class.java)
        val contentPendingIntent = PendingIntent.getActivity(
            this, 0, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return androidx.core.app.NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .setContentIntent(contentPendingIntent)
            .addAction(0, getString(R.string.btn_stop), stopPendingIntent)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun acquireWakeLock() {
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "DarkRec::RecordingWakeLock"
        ).apply { acquire(12 * 60 * 60 * 1000L) } // safety cap: 12h max hold
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) wakeLock?.release()
        wakeLock = null
    }

    override fun onDestroy() {
        timerJob?.cancel()
        segmentJob?.cancel()
        activeRecording?.stop()
        cameraProvider?.unbindAll()
        releaseWakeLock()
        super.onDestroy()
    }
}
