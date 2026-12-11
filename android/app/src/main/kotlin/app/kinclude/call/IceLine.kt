package app.kinclude.call

import app.kinclude.core.IceServer

internal const val DEFAULT_STUN_SERVER = "stun:stun.cloudflare.com:3478"

/** Replaces only the address discovery servers in the settings field, keeping relay logins intact. */
internal fun withStunServers(text: String, stun: List<String>): String {
    val other = text.lineSequence().map(String::trim).filter { it.isNotEmpty() &&
        !it.startsWith("stun:", ignoreCase = true) && !it.startsWith("stuns:", ignoreCase = true) }
    return (stun.asSequence() + other).joinToString("\n")
}

/** A call-server line from settings: a URL, then optionally a TURN username and password. */
fun parseIceLine(line: String): IceServer {
    val parts = line.trim().split(Regex("\\s+"))
    return IceServer(parts[0], parts.getOrNull(1), parts.getOrNull(2))
}
