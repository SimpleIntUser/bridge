package com.phoneagent.app.bridge

import java.net.URI

/** HTTP and ws are for the local bridge only. Commands use E2EE inside the socket. */
internal data class BridgeEndpoint(val infoUrl: String, val socketUrl: String) {
    companion object {
        fun parse(input: String, token: Boolean = false): BridgeEndpoint {
            val raw = input.trim()
            val uri = URI(if ("://" in raw) raw else "ws://$raw")
            val host = requireNotNull(uri.host) { "Не указан адрес ПК" }
            val scheme = uri.scheme.lowercase()
            require(scheme in setOf("http", "https", "ws", "wss"))
            require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
            require(uri.rawPath in setOf("", "/", "/ws") && !uri.rawAuthority.endsWith(":"))
            if (token) require("://" in raw && scheme in setOf("ws", "wss") && uri.rawPath == "/ws")
            val tls = scheme == "https" || scheme == "wss"
            require(tls || isLocalAddress(host)) { "Для ws укажите локальный IP-адрес ПК" }
            val port = when {
                uri.port != -1 -> uri.port
                tls -> 443
                token -> 80
                else -> 8765
            }
            require(port in 1..65535) { "Неверный порт" }
            val address = "$host:$port"
            return BridgeEndpoint(
                (if (tls) "https" else "http") + "://$address/api/pair-info",
                (if (tls) "wss" else "ws") + "://$address/ws"
            )
        }

        private fun isLocalAddress(host: String): Boolean {
            if (host in setOf("localhost", "[::1]")) return true
            val octets = host.split('.').map { it.toIntOrNull() ?: return false }
            if (octets.size != 4 || octets.any { it !in 0..255 } || octets.joinToString(".") != host) return false
            val (a, b) = octets
            return a == 10 || a == 127 || (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) || (a == 169 && b == 254) || (a == 100 && b in 64..127)
        }
    }
}
