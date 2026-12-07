package ly.extender.wifi

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import javax.net.SocketFactory

/**
 * Keeps the repeater alive in the background:
 *  1. Creates a Wi-Fi Direct group (a small access point other devices can join).
 *  2. Runs [ProxyServer] on the group's address, forwarding traffic over the
 *     phone's existing Wi-Fi connection.
 */
class ExtenderService : Service() {

    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val EXTRA_NAME = "name"
        const val EXTRA_PASS = "pass"
        const val PROXY_PORT = 8282
        private const val CHANNEL_ID = "extender"
        private const val NOTIF_ID = 1
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var p2p: WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    private var proxy: ProxyServer? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var wifiNetwork: Network? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { shutdown(); return START_NOT_STICKY }
            ACTION_START -> {
                if (ExtenderState.running) return START_STICKY
                startAsForeground(getString(R.string.notif_starting))
                startRepeater(
                    intent.getStringExtra(EXTRA_NAME) ?: "Extender",
                    intent.getStringExtra(EXTRA_PASS) ?: "12345678",
                )
            }
        }
        return START_STICKY
    }

    private fun startRepeater(name: String, pass: String) {
        ExtenderState.running = true
        ExtenderState.status = getString(R.string.status_starting)
        acquireLocks()
        trackWifiNetwork()

        p2p = getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
        channel = p2p.initialize(this, mainLooper) {
            ExtenderState.status = getString(R.string.status_p2p_lost)
        }

        // Remove any stale group first, then create ours.
        @SuppressLint("MissingPermission")
        fun create() {
            val tag = (('A'..'Z') + ('0'..'9')).shuffled().take(2).joinToString("")
            val cleanName = name.filter { it.isLetterOrDigit() || it == '_' || it == '-' }
                .take(20).ifEmpty { "Extender" }
            val config = WifiP2pConfig.Builder()
                .setNetworkName("DIRECT-$tag-$cleanName")
                .setPassphrase(pass)
                .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
                .build()
            p2p.createGroup(channel, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    ExtenderState.status = getString(R.string.status_group_ok)
                    handler.postDelayed({ startProxy(); pollGroup() }, 1500)
                }
                override fun onFailure(reason: Int) {
                    ExtenderState.status = getString(R.string.status_group_fail, reasonText(reason))
                    handler.postDelayed({ shutdown(keepStatus = true) }, 100)
                }
            })
        }
        p2p.removeGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = create()
            override fun onFailure(reason: Int) = create()
        })
    }

    private fun startProxy() {
        if (proxy != null) return
        val server = ProxyServer(PROXY_PORT) {
            wifiNetwork?.socketFactory ?: SocketFactory.getDefault()
        }
        try {
            server.start()
            proxy = server
            ExtenderState.proxy = server
        } catch (e: Exception) {
            ExtenderState.status = getString(R.string.status_proxy_fail, e.message ?: "")
        }
    }

    /** Refresh group details (SSID, password, clients) every few seconds. */
    @SuppressLint("MissingPermission")
    private fun pollGroup() {
        if (!ExtenderState.running) return
        val ch = channel ?: return
        try {
            p2p.requestGroupInfo(ch) { group ->
                if (group != null) {
                    ExtenderState.ssid = group.networkName
                    ExtenderState.passphrase = group.passphrase
                    ExtenderState.clients = group.clientList.size
                }
            }
            p2p.requestConnectionInfo(ch) { info ->
                info?.groupOwnerAddress?.hostAddress?.let {
                    ExtenderState.ownerIp = it
                    proxy?.pacHost = it
                }
            }
        } catch (_: SecurityException) {}

        ExtenderState.upstreamWifi = wifiNetwork != null
        if (proxy != null) {
            ExtenderState.status = if (wifiNetwork != null) getString(R.string.status_running)
            else getString(R.string.status_no_wifi)
            updateNotification()
        }
        handler.postDelayed({ pollGroup() }, 3000)
    }

    /** Follow the phone's real (internet-capable) Wi-Fi so upstream traffic uses it. */
    private fun trackWifiNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { wifiNetwork = network }
            override fun onLost(network: Network) {
                if (wifiNetwork == network) wifiNetwork = null
            }
        }
        cm.registerNetworkCallback(req, cb)
        netCallback = cb
    }

    private fun acquireLocks() {
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "extender:wifi")
            .apply { setReferenceCounted(false); acquire() }
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "extender:cpu")
            .apply { setReferenceCounted(false); acquire() }
    }

    private fun shutdown(keepStatus: Boolean = false) {
        handler.removeCallbacksAndMessages(null)
        proxy?.stop()
        proxy = null
        channel?.let { ch ->
            try { p2p.removeGroup(ch, null) } catch (_: Exception) {}
            ch.close()
        }
        channel = null
        netCallback?.let {
            try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
            catch (_: Exception) {}
        }
        netCallback = null
        wifiLock?.release(); wifiLock = null
        wakeLock?.release(); wakeLock = null
        val last = ExtenderState.status
        ExtenderState.reset()
        ExtenderState.status = if (keepStatus) last else getString(R.string.status_stopped)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (ExtenderState.running) shutdown()
        super.onDestroy()
    }

    private fun reasonText(reason: Int) = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> getString(R.string.reason_unsupported)
        WifiP2pManager.BUSY -> getString(R.string.reason_busy)
        else -> getString(R.string.reason_error)
    }

    // ---- Notification ----

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ExtenderService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_wifi)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stop).build())
            .build()
    }

    private fun startAsForeground(text: String) {
        startForeground(NOTIF_ID, buildNotification(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }

    private fun updateNotification() {
        val text = getString(R.string.notif_running, ExtenderState.ssid ?: "-", ExtenderState.clients)
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }
}
