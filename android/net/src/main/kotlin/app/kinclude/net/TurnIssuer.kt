package app.kinclude.net

import app.kinclude.core.IceServer
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** A device's access code is sent only to the configured HTTPS issuer. */
class TurnIssuer private constructor(val endpoint: HttpUrl, val accessCode: String) {
    override fun toString() = "TurnIssuer(redacted)"

    companion object {
        private val accessCodePattern = Regex("[A-Za-z0-9_-]{43,128}")

        fun parse(address: String, code: String): TurnIssuer? {
            val endpoint = address.trim()
            val accessCode = code.trim()
            if (endpoint.isEmpty() && accessCode.isEmpty()) return null
            val url = endpoint.toHttpUrlOrNull()
            require(endpoint.startsWith("https://") && endpoint.length <= 2048 &&
                endpoint.none { it <= ' ' || it == '\u007f' || it in "\\?#" } &&
                url != null && url.encodedUsername.isEmpty() && url.encodedPassword.isEmpty() &&
                accessCodePattern.matches(accessCode)) {
                "Enter the HTTPS address and access code from your call relay operator."
            }
            return TurnIssuer(url, accessCode)
        }
    }
}

/** A KithMoot-compatible TURN login. Issued logins stay in memory. */
object TurnIssuerClient {
    private const val MAX_BYTES = 16_384L
    private const val TIMEOUT_MS = 4_000L
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS).build()
    private val turnUrl = Regex(
        """(turns?):(\[[0-9a-f:.]+]|[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?)(?::([0-9]{1,5}))?(?:\?transport=(udp|tcp))?""",
        RegexOption.IGNORE_CASE,
    )

    suspend fun fetch(issuer: TurnIssuer): List<IceServer>? = fetch(issuer, client)

    internal suspend fun fetch(issuer: TurnIssuer, http: OkHttpClient): List<IceServer>? =
        withTimeoutOrNull(TIMEOUT_MS) {
            val started = System.nanoTime()
            val request = Request.Builder().url(issuer.endpoint)
                .header("Authorization", "Bearer ${issuer.accessCode}")
                .header("Cache-Control", "no-store")
                .build()
            suspendCancellableCoroutine { pending ->
                val call = http.newCall(request)
                pending.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) = pending.resume(null)

                    override fun onResponse(call: Call, response: Response) {
                        val login = runCatching {
                            response.use {
                                val body = it.body ?: return@use null
                                val type = body.contentType() ?: return@use null
                                if (!it.isSuccessful || type.type != "application" || type.subtype != "json" ||
                                    body.contentLength() > MAX_BYTES) return@use null
                                val source = body.source()
                                if (source.request(MAX_BYTES + 1)) return@use null
                                val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(source.readByteArray())).toString()
                                parse(text, started)
                            }
                        }.getOrNull()
                        pending.resume(login)
                    }
                })
            }
        }

    internal fun parse(text: String, started: Long): List<IceServer>? = runCatching {
        val body = Json.parseToJsonElement(text).jsonObject
        require(body.keys.all { it in setOf("urls", "username", "credential", "ttl", "credentialType") })
        fun string(value: Any?): String = (value as JsonPrimitive).also { require(it.isString) }.content
        require(body["credentialType"]?.let { string(it) == "password" } != false)
        val ttl = (body["ttl"] as JsonPrimitive).also { require(!it.isString) }.content.toLong()
        require(ttl in 3_600L..86_400L)
        val username = string(body["username"])
        val credential = string(body["credential"])
        require(username.isNotBlank() && username.length <= 1024 && credential.isNotEmpty() && credential.length <= 1024 &&
            (username + credential).none { it.code < 32 || it.code == 127 })
        val urls = when (val values = body["urls"]) {
            is JsonArray -> values.map(::string)
            else -> listOf(string(values))
        }
        require(urls.size in 1..8)
        val expires = started + TimeUnit.SECONDS.toNanos(ttl)
        urls.distinct().map { url ->
            require(url.length <= 512)
            val (scheme, _, port, transport) = requireNotNull(turnUrl.matchEntire(url)).destructured
            require(port.isEmpty() || port.toInt() in 1..65535)
            require(!scheme.equals("turns", true) || !transport.equals("udp", true))
            IceServer(url, username, credential, expires)
        }
    }.getOrNull()
}
