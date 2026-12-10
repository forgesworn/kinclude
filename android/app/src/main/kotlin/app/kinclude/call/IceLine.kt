package app.kinclude.call

import app.kinclude.core.IceServer

/** A call-server line from settings: a URL, then optionally a TURN username and password. */
fun parseIceLine(line: String): IceServer {
    val parts = line.trim().split(Regex("\\s+"))
    return IceServer(parts[0], parts.getOrNull(1), parts.getOrNull(2))
}

/** Saving the old network settings could copy the former default next to a chosen relay. */
internal fun savedIceLines(text: String?): List<String> = text?.lineSequence()
    ?.filter { it.isNotBlank() && !it.trim().equals("stun:stun.cloudflare.com:3478", ignoreCase = true) }
    ?.toList().orEmpty()
