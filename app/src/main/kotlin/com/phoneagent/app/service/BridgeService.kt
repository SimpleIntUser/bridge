package com.phoneagent.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.phoneagent.app.MainActivity
import com.phoneagent.app.R

import com.phoneagent.app.bridge.BridgeConnectionStatus
import com.phoneagent.app.bridge.PcBridgeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class BridgeService : Service() {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private var watcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            PcBridgeManager.disconnect()
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, buildNotification("Подключение к ПК…"))
        watcher?.cancel()
        watcher = scope.launch {
            PcBridgeManager.state.collect { state ->
                if (state.status !in activeStates) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(startId)
                } else if (state.status == BridgeConnectionStatus.CONNECTED) {
                    startForeground(NOTIFICATION_ID, buildNotification("Управление через MCP · " + state.pcName))
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Подключение к ПК",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Показывает подключение и позволяет отключить ПК"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(status: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openAppPending = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, BridgeService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("bridge активен")
            .setContentText(status)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openAppPending)
            .addAction(0, "Отключить ПК", stopPending)
            .build()
    }

    companion object {
        private const val ACTION_STOP = "com.phoneagent.app.action.STOP"
        private const val NOTIFICATION_ID = 101
        private const val CHANNEL_ID = "bridge_connection"
        val activeStates = setOf(
            BridgeConnectionStatus.PAIRING, BridgeConnectionStatus.CONNECTING, BridgeConnectionStatus.CONNECTED
        )
    }
}
