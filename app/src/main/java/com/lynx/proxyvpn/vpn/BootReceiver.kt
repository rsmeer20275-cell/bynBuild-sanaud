package com.lynx.proxyvpn.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val prefs = context.getSharedPreferences("lynx_prefs", Context.MODE_PRIVATE)
            val autoReconnect = prefs.getBoolean("auto_reconnect", false)
            val host = prefs.getString("last_host", null)
            val port = prefs.getInt("last_port", 1080)
            val type = prefs.getString("last_type", "SOCKS5")
            if (autoReconnect && host != null && VpnService.prepare(context) == null) {
                val svc = Intent(context, ProxyVpnService::class.java).apply {
                    action = ProxyVpnService.ACTION_START
                    putExtra(ProxyVpnService.EXTRA_HOST, host)
                    putExtra(ProxyVpnService.EXTRA_PORT, port)
                    putExtra(ProxyVpnService.EXTRA_TYPE, type)
                }
                ContextCompat.startForegroundService(context, svc)
            }
        }
    }
}
