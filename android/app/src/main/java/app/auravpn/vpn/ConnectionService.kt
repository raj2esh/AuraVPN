package app.auravpn.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import app.auravpn.MainActivity
import app.auravpn.R
import app.auravpn.domain.ConnectionState
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import javax.inject.Inject

/**
 * Keeps the process alive and shows the mandatory ongoing notification while a VPN session exists.
 * The tunnel itself runs in the WireGuard library's VpnService; this service only mirrors the real state.
 */
@AndroidEntryPoint
class ConnectionService : Service() {
    @Inject lateinit var manager: VpnManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) manager.disconnect()
        ensureChannel()
        startForegroundCompat(build(manager.state.value))
        if (watching == null) watching = scope.launch {
            manager.state.collect { s ->
                if (s is ConnectionState.Disconnected || s is ConnectionState.Error) {
                    stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
                } else getSystemService(NotificationManager::class.java).notify(ID, build(s))
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED) else startForeground(ID, n)
    }

    private fun ensureChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "VPN status", NotificationManager.IMPORTANCE_LOW).apply { description = "Shows while AuraVPN is connecting or connected"; setShowBadge(false) })
    }

    private fun build(s: ConnectionState): Notification {
        val (title, text) = when (s) {
            is ConnectionState.Connected -> "AuraVPN is on" to "Your traffic is going through the VPN"
            is ConnectionState.Reconnecting -> "AuraVPN is reconnecting" to "You are not protected until it reconnects"
            is ConnectionState.Disconnecting -> "AuraVPN is disconnecting" to ""
            else -> "AuraVPN is connecting" to "You are not protected yet"
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, ConnectionService::class.java).setAction(ACTION_DISCONNECT), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_stat_vpn).setContentTitle(title).setContentText(text)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open).addAction(0, "Disconnect", stop).setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE).build()
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    companion object {
        const val CHANNEL = "vpn_status"; const val ID = 1; const val ACTION_DISCONNECT = "app.auravpn.DISCONNECT"
        fun start(context: Context) = androidx.core.content.ContextCompat.startForegroundService(context, Intent(context, ConnectionService::class.java))
    }
}
