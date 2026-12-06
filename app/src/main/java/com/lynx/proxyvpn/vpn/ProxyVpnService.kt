package com.lynx.proxyvpn.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import com.lynx.proxyvpn.MainActivity
import com.lynx.proxyvpn.R
import com.lynx.proxyvpn.model.ProxyServer
import com.lynx.proxyvpn.model.ProxyType
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArrayList

class ProxyVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.lynx.proxyvpn.START"
        const val ACTION_STOP = "com.lynx.proxyvpn.STOP"
        const val EXTRA_HOST = "extra_host"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_TYPE = "extra_type"
        const val EXTRA_USER = "extra_user"
        const val EXTRA_PASS = "extra_pass"
        const val EXTRA_APP_MODE = "extra_app_mode"
        const val EXTRA_APPS = "extra_apps"
        const val EXTRA_DNS = "extra_dns"
        const val EXTRA_MTU = "extra_mtu"
        const val EXTRA_ADBLOCK = "extra_adblock"
        const val EXTRA_KILLSWITCH = "extra_killswitch"
        const val EXTRA_FAILOVER = "extra_failover"
        const val EXTRA_AUTOROTATE = "extra_autorate"
        const val EXTRA_LANBYPASS = "extra_lanbypass"
        const val EXTRA_BLOCKED_DOMAINS = "extra_blocked_domains"

        @Volatile var isRunning = false
        @Volatile var txBytes: Long = 0L
        @Volatile var rxBytes: Long = 0L
        @Volatile var blockedCount: Long = 0L
        @Volatile var txSpeedBps: Long = 0L
        @Volatile var rxSpeedBps: Long = 0L
        @Volatile var sessionSec: Long = 0L
        @Volatile var currentProxy: ProxyServer? = null

        val fallbackProxies = CopyOnWriteArrayList<ProxyServer>()
        val recentLogs = CopyOnWriteArrayList<String>()
        var statusListener: ((Boolean, Long, Long, Long, Long, Long, Long, ProxyServer?) -> Unit)? = null
        var logListener: ((String) -> Unit)? = null
    }

    private var vpnInterface: ParcelFileDescriptor? = null
    private var forwarder: TunForwarder? = null
    private val handler = Handler(Looper.getMainLooper())
    private var lastTx = 0L
    private var lastRx = 0L
    private var autoFailover = true
    private var autoRotate = false
    private var rotateCounterSec = 0

    private val speedRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            sessionSec++
            val curTx = txBytes
            val curRx = rxBytes
            txSpeedBps = (curTx - lastTx).coerceAtLeast(0L)
            rxSpeedBps = (curRx - lastRx).coerceAtLeast(0L)
            lastTx = curTx
            lastRx = curRx

            if (autoRotate) {
                rotateCounterSec++
                if (rotateCounterSec >= 300) {
                    rotateCounterSec = 0
                    rotateToNextProxy("[AUTO-ROTATE]")
                }
            }

            updateNotification()
            statusListener?.invoke(true, curTx, curRx, blockedCount, txSpeedBps, rxSpeedBps, sessionSec, currentProxy)
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopVpn()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val host = intent.getStringExtra(EXTRA_HOST) ?: return START_NOT_STICKY
                val port = intent.getIntExtra(EXTRA_PORT, 1080)
                val type = ProxyType.valueOf(intent.getStringExtra(EXTRA_TYPE) ?: ProxyType.SOCKS5.name)
                val user = intent.getStringExtra(EXTRA_USER)
                val pass = intent.getStringExtra(EXTRA_PASS)
                val appMode = intent.getIntExtra(EXTRA_APP_MODE, 0)
                val apps = intent.getStringArrayListExtra(EXTRA_APPS) ?: arrayListOf()
                val dns = intent.getStringExtra(EXTRA_DNS) ?: "1.1.1.1"
                val mtu = intent.getIntExtra(EXTRA_MTU, 1500)
                val adBlock = intent.getBooleanExtra(EXTRA_ADBLOCK, true)
                val killSwitch = intent.getBooleanExtra(EXTRA_KILLSWITCH, false)
                autoFailover = intent.getBooleanExtra(EXTRA_FAILOVER, true)
                autoRotate = intent.getBooleanExtra(EXTRA_AUTOROTATE, false)
                val lanBypass = intent.getBooleanExtra(EXTRA_LANBYPASS, true)
                val blockedDomains = (intent.getStringArrayListExtra(EXTRA_BLOCKED_DOMAINS) ?: arrayListOf()).toSet()

                val proxy = ProxyServer(host, port, type, username = user, password = pass)
                startVpn(proxy, appMode, apps, dns, mtu, adBlock, killSwitch, lanBypass, blockedDomains)
            }
        }
        return START_STICKY
    }

    private fun startVpn(
        proxy: ProxyServer,
        appMode: Int,
        apps: List<String>,
        dns: String,
        mtu: Int,
        adBlock: Boolean,
        killSwitch: Boolean,
        lanBypass: Boolean,
        blockedDomains: Set<String>
    ) {
        stopVpnInternal()
        createNotificationChannel()
        currentProxy = proxy
        startForeground(1, buildNotification(proxy))

        val builder = Builder()
            .setSession("Lynx Proxy VPN")
            .addAddress("10.10.0.2", 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer(dns)
            .addDnsServer("8.8.8.8")
            .setMtu(mtu)

        try {
            if (appMode == 1 && apps.isNotEmpty()) {
                for (pkg in apps) {
                    if (pkg != packageName) {
                        try { builder.addAllowedApplication(pkg) } catch (_: Exception) {}
                    }
                }
            } else if (appMode == 2 && apps.isNotEmpty()) {
                builder.addDisallowedApplication(packageName)
                for (pkg in apps) {
                    try { builder.addDisallowedApplication(pkg) } catch (_: Exception) {}
                }
            } else {
                builder.addDisallowedApplication(packageName)
            }
        } catch (_: Exception) {
        }

        vpnInterface = builder.establish()
        val pfd = vpnInterface ?: return

        isRunning = true
        txBytes = 0L
        rxBytes = 0L
        blockedCount = 0L
        sessionSec = 0L
        lastTx = 0L
        lastRx = 0L
        rotateCounterSec = 0

        val input = FileInputStream(pfd.fileDescriptor)
        val output = FileOutputStream(pfd.fileDescriptor)
        val safeMss = (mtu - 140).coerceIn(1100, 1400)
        forwarder = TunForwarder(
            this,
            proxy,
            input,
            output,
            maxSegmentSize = safeMss,
            adBlockEnabled = adBlock,
            killSwitchEnabled = killSwitch,
            lanBypassEnabled = lanBypass,
            blockedDomains = blockedDomains,
            onStatsUpdate = { tx, rx, blk ->
                txBytes = tx
                rxBytes = rx
                blockedCount = blk
            },
            onConnectionLog = { entry ->
                if (recentLogs.size > 150) recentLogs.removeAt(0)
                recentLogs.add(entry)
                logListener?.invoke(entry)
            },
            onProxyFailure = {
                if (autoFailover) {
                    rotateToNextProxy("[AUTO-FAILOVER]")
                }
            }
        ).also { it.start() }

        handler.postDelayed(speedRunnable, 1000L)
    }

    private fun rotateToNextProxy(tag: String) {
        val list = fallbackProxies.toList()
        if (list.isEmpty()) return
        val cur = currentProxy
        val idx = list.indexOfFirst { it.uniqueKey == cur?.uniqueKey }
        val next = list[(idx + 1) % list.size]
        currentProxy = next
        forwarder?.proxy = next
        val msg = "$tag Switched to ${next.address} (${next.type.name})"
        recentLogs.add(msg)
        logListener?.invoke(msg)
    }

    private fun stopVpn() {
        val prefs = getSharedPreferences("lynx_prefs", MODE_PRIVATE)
        val prevTotal = prefs.getLong("total_usage", 0L)
        prefs.edit().putLong("total_usage", prevTotal + txBytes + rxBytes).apply()

        stopVpnInternal()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopVpnInternal() {
        isRunning = false
        handler.removeCallbacks(speedRunnable)
        forwarder?.stop()
        forwarder = null
        try { vpnInterface?.close() } catch (_: Exception) {}
        vpnInterface = null
        statusListener?.invoke(false, txBytes, rxBytes, blockedCount, 0L, 0L, sessionSec, currentProxy)
    }

    override fun onDestroy() {
        stopVpnInternal()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel("vpn_channel", "Lynx Proxy VPN", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun updateNotification() {
        val p = currentProxy ?: return
        getSystemService(NotificationManager::class.java)?.notify(1, buildNotification(p))
    }

    private fun buildNotification(proxy: ProxyServer): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val up = "${txSpeedBps / 1024} KB/s"
        val down = "${rxSpeedBps / 1024} KB/s"
        val h = sessionSec / 3600
        val m = (sessionSec % 3600) / 60
        val s = sessionSec % 60
        val tStr = String.format("%02d:%02d:%02d", h, m, s)
        return NotificationCompat.Builder(this, "vpn_channel")
            .setContentTitle("Lynx VPN ($tStr): ${proxy.address}")
            .setContentText("↑ $up  |  ↓ $down  |  محجوب: $blockedCount")
            .setSmallIcon(R.drawable.ic_shield)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }
}
