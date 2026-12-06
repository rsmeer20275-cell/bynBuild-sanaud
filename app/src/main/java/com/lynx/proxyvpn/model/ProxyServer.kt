package com.lynx.proxyvpn.model

import java.io.Serializable

enum class ProxyType {
    SOCKS5,
    SOCKS4,
    SOCKS4A,
    HTTP,
    HTTPS,
    SSL_TUNNEL
}

data class ProxyServer(
    val host: String,
    val port: Int,
    val type: ProxyType,
    val latencyMs: Long = -1L,
    val country: String = "GL",
    val anonymity: String = "Elite",
    val username: String? = null,
    val password: String? = null,
    var isFavorite: Boolean = false
) : Serializable {
    val address: String get() = "$host:$port"
    val uniqueKey: String get() = "${type.name}:$host:$port"
    val countryFlag: String
        get() {
            val code = country.trim().uppercase()
            if (code.length != 2 || code == "GL" || !code.all { it in 'A'..'Z' }) return "🌐"
            val first = Character.codePointAt(code, 0) - 0x41 + 0x1F1E6
            val second = Character.codePointAt(code, 1) - 0x41 + 0x1F1E6
            return String(Character.toChars(first)) + String(Character.toChars(second))
        }
}
