package app.kinclude.net

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class TurnIssuerTest {
    private val accessCode = "x".repeat(43)
    private val answer = """{"urls":["turn:relay.example:3478","turns:relay.example:443?transport=tcp"],
        "username":"temporary-user","credential":"temporary-password","ttl":3600}"""

    @Test fun rejectsAddressesThatCouldExposeTheCode() {
        for (address in listOf("http://issuer.example/turn", "https://issuer.example/turn?code=x",
            "https://issuer.example/turn#", "https://issuer.example@other.example/turn", "//issuer.example/turn")) {
            assertThrows(IllegalArgumentException::class.java) { TurnIssuer.parse(address, accessCode) }
        }
        assertNull(TurnIssuer.parse("", ""))
        assertNotNull(TurnIssuer.parse("https://issuer.example/turn", accessCode))
    }

    @Test fun onlyAcceptsBoundedTemporaryTurnLogins() {
        val began = 100L
        val servers = requireNotNull(TurnIssuerClient.parse(answer, began))
        assertEquals(2, servers.size)
        assertTrue(servers.all { it.expiresAtNanos == began + TimeUnit.HOURS.toNanos(1) })
        for (invalid in listOf(answer.replace("3600", "3599"), answer.replace("3600", "\"3600\""),
            answer.replace("turn:relay.example:3478", "stun:relay.example:3478"),
            answer.replace("turn:relay.example:3478", "turn:user:pass@relay.example:3478"),
            answer.replace("\"ttl\":3600", "\"secret\":\"host-key\",\"ttl\":3600"))) {
            assertNull(TurnIssuerClient.parse(invalid, began))
        }
    }

    @Test fun sendsOnlyTheAccessCodeAndRefusesARefusalRedirectOrOversizedResponse() = runBlocking {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val client = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
            .followRedirects(false).followSslRedirects(false).build()
        MockWebServer().use { server ->
            server.useHttps(serverTls.sslSocketFactory(), false)
            server.start()
            val issuer = requireNotNull(TurnIssuer.parse(server.url("/turn").toString(), accessCode))
            server.enqueue(MockResponse().addHeader("Content-Type", "application/json").setBody(answer))
            val login = TurnIssuerClient.fetch(issuer, client)
            assertEquals("temporary-user", login?.first()?.username)
            val request = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("GET /turn HTTP/1.1", request.requestLine)
            assertEquals("Bearer $accessCode", request.getHeader("Authorization"))
            assertNull(request.getHeader("Referer"))
            assertNull(request.getHeader("Cookie"))
            assertEquals(0L, request.bodySize)
            server.enqueue(MockResponse().setResponseCode(401))
            assertNull(TurnIssuerClient.fetch(issuer, client))
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", server.url("/other").toString()))
            assertNull(TurnIssuerClient.fetch(issuer, client))
            server.enqueue(MockResponse().addHeader("Content-Type", "application/json").setChunkedBody("a".repeat(16_385), 1024))
            assertNull(TurnIssuerClient.fetch(issuer, client))
            assertEquals(4, server.requestCount)
        }
    }
}
