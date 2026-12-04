package com.moteagent.mote.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.moteagent.mote.MoteRuntime
import com.moteagent.mote.moteRuntime
import com.moteagent.mote.network.LinkState
import com.moteagent.mote.network.protocol.MoteEvent
import com.moteagent.mote.overlay.ApprovalOverlay
import com.moteagent.mote.overlay.MoteOverlayManager
import com.moteagent.mote.state.ApprovalPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

class MoteForegroundService : Service() {
    private lateinit var runtime: MoteRuntime
    private lateinit var notifications: MoteNotificationManager
    private lateinit var overlay: MoteOverlayManager
    private lateinit var approvalOverlay: ApprovalOverlay
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var connectivity: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        runtime = moteRuntime
        notifications = MoteNotificationManager(this)
        notifications.createChannels()
        overlay = MoteOverlayManager(this, runtime)
        approvalOverlay = ApprovalOverlay(this, runtime)
        watchNetwork()
        serviceScope.launch {
            runtime.client.status.collect { status ->
                notifications.updateForeground(status.detail)
            }
        }
        serviceScope.launch {
            runtime.state.approval.collect { approval ->
                if (approval == null || approval.phase != ApprovalPhase.ACTIVE) {
                    notifications.dismissApproval(approval?.request?.requestId)
                }
            }
        }
        serviceScope.launch {
            runtime.client.events.collect { event ->
                when (event) {
                    is MoteEvent.ProactivePush -> {
                        val quiet = runtime.settings.quietHours.isQuiet()
                        if (!notifications.showProactivePush(event.data, quiet)) {
                            runtime.state.addLog("Notification permission disabled; briefing kept in chat & orb")
                        } else if (quiet) {
                            runtime.state.addLog("Quiet hours active; briefing delivered silently")
                        }
                    }
                    is MoteEvent.ApprovalRequest -> {
                        // Always post the high-priority notification: it is the
                        // only surface that works when the overlay permission
                        // has been revoked. The full-screen card and the panel
                        // remain the primary approval surfaces.
                        val notified = notifications.showApprovalRequest(event.data)
                        if (!Settings.canDrawOverlays(this@MoteForegroundService)) {
                            runtime.state.addLog("Cannot show full-screen approval: overlay permission not granted")
                            if (!notified) {
                                runtime.state.addLog("Approval kept in main screen; enable notifications or overlay permission")
                            }
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        notifications.createChannels()
        ServiceCompat.startForeground(
            this,
            MoteNotificationManager.SERVICE_NOTIFICATION_ID,
            notifications.foregroundNotification(),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val linkState = runtime.client.status.value.state
        if (linkState == LinkState.DISCONNECTED || linkState == LinkState.ERROR) runtime.connect()
        if (intent?.action == ACTION_SHOW_OVERLAY || intent?.action == ACTION_START || intent == null) {
            if (Settings.canDrawOverlays(this)) {
                overlay.showDot()
            } else {
                runtime.state.addLog("Overlay permission not granted; foreground service running without floating orb")
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        unregisterNetwork()
        approvalOverlay.destroy()
        overlay.destroy()
        runtime.client.disconnect()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun watchNetwork() {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // Skip the 1-30 s backoff after Wi-Fi/cellular handover.
                runtime.client.retryNow()
            }
        }
        runCatching { manager.registerDefaultNetworkCallback(callback) }
            .onSuccess {
                connectivity = manager
                networkCallback = callback
            }
    }

    private fun unregisterNetwork() {
        val manager = connectivity
        val callback = networkCallback
        if (manager != null && callback != null) {
            runCatching { manager.unregisterNetworkCallback(callback) }
        }
        connectivity = null
        networkCallback = null
    }

    companion object {
        const val ACTION_START = "com.moteagent.mote.action.START"
        const val ACTION_SHOW_OVERLAY = "com.moteagent.mote.action.SHOW_OVERLAY"
        const val ACTION_STOP = "com.moteagent.mote.action.STOP"

        /** True while the foreground service (and therefore the dot) is alive. */
        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context, action: String = ACTION_START) {
            val intent = Intent(context, MoteForegroundService::class.java).setAction(action)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
