package com.checkpointvpn.oneclick.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.util.Log
import com.checkpointvpn.oneclick.MainActivity
import com.checkpointvpn.oneclick.R
import com.checkpointvpn.oneclick.core.AppPrefs
import com.checkpointvpn.oneclick.core.SecretStore
import com.checkpointvpn.oneclick.core.SplitDestinations
import com.checkpointvpn.oneclick.core.Totp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

class CheckpointVpnService : VpnService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var connectJob: Job? = null
    private val userDisconnected = AtomicBoolean(false)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        NativeBridge.ensureLoaded(filesDir.absolutePath)
        registerNetworkMonitor()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                disconnectAndStop()
                return START_NOT_STICKY
            }
            ACTION_CONNECT, null -> {
                startVpnSession()
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    override fun onRevoke() {
        disconnectAndStop()
        super.onRevoke()
    }

    override fun onDestroy() {
        unregisterNetworkMonitor()
        userDisconnected.set(true)
        NativeBridge.nativeDisconnect()
        scope.cancel()
        VpnStateHolder.update(this) { it.copy(status = VpnStatus.IDLE, ipAddress = null) }
        super.onDestroy()
    }

    private fun startVpnSession() {
        if (connectJob?.isActive == true) return
        userDisconnected.set(false)

        val prefs = AppPrefs(this).load()
        val secrets = SecretStore(this)
        val site = prefs.site.trim()
        val username = prefs.username.trim()
        val loginType = prefs.loginType.trim().ifBlank { "vpn_VPN_RA" }

        val validationError = when {
            site.isEmpty() -> "No VPN gateway configured."
            username.isEmpty() -> "Username is empty."
            !secrets.hasPassword(site) -> "Save the VPN password for $site first."
            !secrets.hasTotpSecret(site) -> "Save the TOTP secret for $site first."
            else -> null
        }
        if (validationError != null) {
            VpnStateHolder.update(this) {
                it.copy(status = VpnStatus.IDLE, server = site.ifEmpty { null }, ipAddress = null, lastError = validationError)
            }
            stopSelf()
            return
        }

        val password = secrets.getPassword(site).orEmpty()
        val totpSecret = try {
            Totp.parseSecret(secrets.getTotpSecret(site).orEmpty())
        } catch (e: Exception) {
            VpnStateHolder.update(this) {
                it.copy(status = VpnStatus.IDLE, server = site, ipAddress = null, lastError = e.message)
            }
            stopSelf()
            return
        }

        promoteForeground("Connecting to $site…")
        VpnStateHolder.update(this) {
            it.copy(status = VpnStatus.CONNECTING, server = site, ipAddress = null, lastError = null)
        }

        connectJob = scope.launch {
            try {
                val ignoreRoutes = SplitDestinations.resolveIgnoreRoutes(prefs.excludeDestinations)
                val ignoreSet = ignoreRoutes.toSet()
                val addRoutes = SplitDestinations.resolveAddRoutes(prefs.splitDestinations)
                    .filterNot { it in ignoreSet }

                var lastError: String? = null
                for (attempt in 1..2) {
                    if (userDisconnected.get()) break

                    val remainingMs = Totp.millisRemaining(totpSecret.period)
                    if (remainingMs < Totp.ROLLOVER_SAFETY_MS) {
                        delay(remainingMs + 350L)
                    }
                    if (userDisconnected.get()) break

                    val mfaCode = Totp.code(totpSecret)
                    val configJson = JSONObject().apply {
                        put("server", site)
                        put("loginType", loginType)
                        put("username", username)
                        put("password", password)
                        put("mfaCode", mfaCode)
                        put("ignoreServerCert", prefs.ignoreServerCert)
                        put("addRoutes", JSONArray(addRoutes))
                        put("ignoreRoutes", JSONArray(ignoreRoutes))
                    }.toString()

                    val callbacks = object : NativeCallbacks {
                        override fun establishTun(specJson: String): Int {
                            return buildAndEstablishTun(site, specJson, ignoreRoutes)
                        }

                        override fun onStateChanged(state: String, detail: String) {
                            when (state) {
                                "connecting" -> {
                                    VpnStateHolder.update(this@CheckpointVpnService) {
                                        it.copy(status = VpnStatus.CONNECTING, server = site, ipAddress = null)
                                    }
                                    updateNotification("Connecting to $site…")
                                }
                                "connected" -> {
                                    val ip = runCatching { JSONObject(detail).optString("ip").takeIf { it.isNotBlank() } }.getOrNull()
                                    VpnStateHolder.update(this@CheckpointVpnService) {
                                        it.copy(status = VpnStatus.CONNECTED, server = site, ipAddress = ip, lastError = null)
                                    }
                                    val label = if (ip != null) "$site · $ip" else site
                                    updateNotification("Connected · $label")
                                }
                                "disconnected" -> {
                                    // Final state settled after retry loop exits.
                                }
                            }
                        }
                    }

                    val err = NativeBridge.nativeConnect(configJson, callbacks)
                    if (err == null || userDisconnected.get()) {
                        lastError = null
                        break
                    }
                    lastError = err
                    val lower = err.lowercase()
                    val retryable = lower.contains("certificate") ||
                        lower.contains("503") ||
                        lower.contains("challenge") ||
                        lower.contains("timeout") ||
                        lower.contains("unsuccessful")
                    if (attempt == 1 && retryable) {
                        Log.w(TAG, "Attempt 1 failed ($err); retrying once")
                        delay(800L)
                        continue
                    }
                    break
                }

                VpnStateHolder.update(this@CheckpointVpnService) {
                    it.copy(
                        status = VpnStatus.IDLE,
                        server = site,
                        ipAddress = null,
                        lastError = lastError?.let(::friendlyError)
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Connect failed", e)
                VpnStateHolder.update(this@CheckpointVpnService) {
                    it.copy(
                        status = VpnStatus.IDLE,
                        server = site,
                        ipAddress = null,
                        lastError = friendlyError(e.message ?: "Connect failed")
                    )
                }
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun buildAndEstablishTun(site: String, specJson: String, ignoreRoutes: List<String>): Int {
        if (userDisconnected.get()) return -1
        return try {
            val spec = JSONObject(specJson)
            val address = spec.getString("address")
            val prefixLen = spec.optInt("prefixLen", 32).coerceIn(1, 32)
            val mtu = spec.optInt("mtu", 1350).coerceIn(576, 9000)
            val gatewayIp = spec.optString("gatewayIp").takeIf { it.isNotBlank() }
            val fullRoute = spec.optBoolean("fullRoute", false)
            val routes = spec.optJSONArray("routes")
            val dnsServers = spec.optJSONArray("dnsServers")
            val searchDomains = spec.optJSONArray("searchDomains")

            val builder = Builder()
                .setSession(site)
                .setMtu(mtu)
                .addAddress(address, prefixLen)

            // Keep all app sockets (CCC HTTPS, IKE, ESP) outside the TUN so routing loops cannot happen.
            runCatching { builder.addDisallowedApplication(packageName) }

            var addedAnyRoute = false
            if (fullRoute) {
                builder.addRoute("0.0.0.0", 0)
                addedAnyRoute = true
            } else if (routes != null) {
                for (i in 0 until routes.length()) {
                    val cidr = routes.optString(i)
                    parseCidr(cidr)?.let { (ip, len) ->
                        runCatching {
                            builder.addRoute(ip, len)
                            addedAnyRoute = true
                        }
                    }
                }
            }
            if (!addedAnyRoute) {
                builder.addRoute(address, prefixLen)
            }

            if (gatewayIp != null) {
                runCatching {
                    builder.excludeRoute(IpPrefix(InetAddress.getByName(gatewayIp), 32))
                }
            }
            for (cidr in ignoreRoutes) {
                parseCidr(cidr)?.let { (ip, len) ->
                    runCatching {
                        builder.excludeRoute(IpPrefix(InetAddress.getByName(ip), len))
                    }
                }
            }

            if (dnsServers != null) {
                for (i in 0 until dnsServers.length()) {
                    val dns = dnsServers.optString(i)
                    if (dns.isNotBlank()) runCatching { builder.addDnsServer(dns) }
                }
            }
            if (searchDomains != null) {
                for (i in 0 until searchDomains.length()) {
                    val dom = searchDomains.optString(i)
                    if (dom.isNotBlank()) runCatching { builder.addSearchDomain(dom) }
                }
            }

            val pfd = builder.establish() ?: return -1
            pfd.detachFd()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to establish TUN", e)
            -1
        }
    }

    private fun disconnectAndStop() {
        userDisconnected.set(true)
        connectJob?.cancel()
        NativeBridge.nativeDisconnect()
        VpnStateHolder.update(this) { it.copy(status = VpnStatus.IDLE, ipAddress = null) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun registerNetworkMonitor() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = NativeBridge.nativeSetOnline(true)
            override fun onLost(network: Network) = NativeBridge.nativeSetOnline(cm.activeNetwork != null)
        }
        runCatching {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        }
    }

    private fun unregisterNetworkMonitor() {
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Check Point VPN Status",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Active Check Point VPN tunnel status"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val disconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CheckpointVpnService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_tile)
            .setContentTitle("Check Point VPN")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(null, "Disconnect", disconnectIntent).build()
            )
            .build()
    }

    private fun promoteForeground(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun parseCidr(cidr: String): Pair<String, Int>? {
        val parts = cidr.trim().split("/", limit = 2)
        val ip = parts[0]
        val len = if (parts.size == 2) parts[1].toIntOrNull() else 32
        if (ip.isBlank() || len == null || len !in 0..32) return null
        return ip to len
    }

    private fun friendlyError(message: String): String {
        val lower = message.lowercase()
        return if (lower.contains("503") || lower.contains("challenge")) {
            "$message — gateway rejected OTP/password. Wait for a fresh TOTP code and tap Connect again."
        } else {
            message
        }
    }

    companion object {
        private const val TAG = "CheckpointVpnService"
        private const val CHANNEL_ID = "checkpoint_vpn_status"
        private const val NOTIF_ID = 1001
        const val ACTION_CONNECT = "com.checkpointvpn.oneclick.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.checkpointvpn.oneclick.ACTION_DISCONNECT"

        fun start(context: Context) {
            val intent = Intent(context, CheckpointVpnService::class.java).setAction(ACTION_CONNECT)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, CheckpointVpnService::class.java).setAction(ACTION_DISCONNECT)
            runCatching { context.startService(intent) }.onFailure {
                NativeBridge.nativeDisconnect()
                VpnStateHolder.update(context) { state -> state.copy(status = VpnStatus.IDLE, ipAddress = null) }
            }
        }
    }
}
