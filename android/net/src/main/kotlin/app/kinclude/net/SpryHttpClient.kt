package app.kinclude.net

import app.kinclude.core.SpryHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Requests to a family's call server (Spry), over OkHttp. A native client
 * sends no Origin header, which a node accepts; it also sends no cookies and
 * follows no redirects, and an answer over 8 KiB is refused.
 */
class SpryHttpClient(private val client: OkHttpClient = OkHttpClient.Builder()
    .callTimeout(6, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()) : SpryHttp {

    override suspend fun post(url: String, body: ByteArray, authorization: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        // Nodes want exactly application/json, and the bytes that were signed.
        val request = Request.Builder().url(url).post(body.toRequestBody("application/json".toMediaType()))
            .header("Authorization", authorization).header("Cache-Control", "no-store").build()
        withTimeout(6_500) {
            suspendCancellableCoroutine { waiting ->
                val call = client.newCall(request)
                waiting.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) { waiting.resumeWithException(e) }
                    override fun onResponse(call: Call, response: Response) {
                        val result = runCatching {
                            response.use {
                                val stream = requireNotNull(it.body).byteStream()
                                val bytes = ByteArray(8193); var n = 0
                                while (n < bytes.size) { val r = stream.read(bytes, n, bytes.size - n); if (r < 0) break; n += r }
                                require(n <= 8192)
                                it.code to String(bytes, 0, n, Charsets.UTF_8)
                            }
                        }
                        result.fold(waiting::resume, waiting::resumeWithException)
                    }
                })
            }
        }
    }
}
