package com.example.architecture.network

import com.example.architecture.foundation.AppResult
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.runBlocking
import okhttp3.CertificatePinner
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test

class PinnedHttpsClientTest {
    private val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("test-ca").build()
    private val serverCertificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").signedBy(ca).build()
    private val backup = HeldCertificate.Builder().commonName("backup").build()
    private val other = HeldCertificate.Builder().commonName("other").build()
    private val serverTls = HandshakeCertificates.Builder().heldCertificate(serverCertificate, ca.certificate).build()
    private val trustedTls = HandshakeCertificates.Builder().addTrustedCertificate(ca.certificate).build()
    private val trustedClient = OkHttpClient.Builder().sslSocketFactory(trustedTls.sslSocketFactory(), trustedTls.trustManager).build()
    private val livePin = CertificatePinner.pin(serverCertificate.certificate)
    private val backupPin = CertificatePinner.pin(backup.certificate)
    private val otherPin = CertificatePinner.pin(other.certificate)

    private fun withServer(action: (MockWebServer, String) -> Unit) {
        val server = MockWebServer()
        server.useHttps(serverTls.sslSocketFactory(), false)
        server.start()
        try { action(server, "https://localhost:${server.port}/") } finally { server.shutdown() }
    }

    @Test fun acceptsPrimaryAndBackupPinsWithValidTls() = withServer { server, origin -> runBlocking {
        val client = PinnedHttpsClient(PinPolicy(origin, setOf(livePin, backupPin)), trustedClient)
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
        val first = client.execute(NetworkRequest(HttpMethod.GET, "/protected"), "test-access")
        assertEquals(200, (first as AppResult.Success).value.status)
        assertEquals("Bearer test-access", server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("Authorization"))
        // The live certificate is now the backup pin, exercising key rotation configuration.
        val rotated = PinnedHttpsClient(PinPolicy(origin, setOf(otherPin, livePin)), trustedClient)
        server.enqueue(MockResponse().setResponseCode(204))
        assertEquals(204, (rotated.execute(NetworkRequest(HttpMethod.GET, "/protected")) as AppResult.Success).value.status)
    } }

    @Test fun rejectsWrongPinsUntrustedCertificatesAndWrongHost() = withServer { server, origin -> runBlocking {
        val mismatch = PinnedHttpsClient(PinPolicy(origin, setOf(backupPin, otherPin)), trustedClient)
        val result = mismatch.execute(NetworkRequest(HttpMethod.GET, "/"), "test-access") as AppResult.Failure
        assertEquals("TLS_VERIFICATION_FAILED", result.error.code)
        val failedHandshake = server.takeRequest(1, TimeUnit.SECONDS)
        assertTrue(failedHandshake == null || failedHandshake.getHeader("Authorization") == null)
        val untrusted = PinnedHttpsClient(PinPolicy(origin, setOf(livePin, backupPin)))
        assertEquals("TLS_VERIFICATION_FAILED", (untrusted.execute(NetworkRequest(HttpMethod.GET, "/")) as AppResult.Failure).error.code)
        val wrongHost = PinnedHttpsClient(PinPolicy("https://127.0.0.1:${server.port}/", setOf(livePin, backupPin)), trustedClient)
        assertEquals("TLS_VERIFICATION_FAILED", (wrongHost.execute(NetworkRequest(HttpMethod.GET, "/")) as AppResult.Failure).error.code)
    } }

    @Test fun redirectsAreReturnedWithoutForwardingCredentials() = withServer { server, origin -> runBlocking {
        val client = PinnedHttpsClient(PinPolicy(origin, setOf(livePin, backupPin)), trustedClient)
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://127.0.0.1:1/steal"))
        assertEquals(302, (client.execute(NetworkRequest(HttpMethod.GET, "/"), "test-token") as AppResult.Success).value.status)
        assertEquals(1, server.requestCount)
    } }

    @Test fun responseLimitsAndTransportFailuresDoNotCauseAutomaticRetries() = withServer { server, origin -> runBlocking {
        val client = PinnedHttpsClient(PinPolicy(origin, setOf(livePin, backupPin)), trustedClient)
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(ByteArray(1_048_577))))
        val oversized = client.execute(NetworkRequest(HttpMethod.GET, "/")) as AppResult.Failure
        assertEquals("RESPONSE_TOO_LARGE", oversized.error.code)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        val failed = client.execute(NetworkRequest(HttpMethod.POST, "/mutation")) as AppResult.Failure
        assertEquals("NETWORK_UNAVAILABLE", failed.error.code)
        assertEquals(2, server.requestCount)
    } }

    @Test fun rejectsCleartextIncompleteAndMalformedPolicies() {
        val a = "sha256/" + Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
        val b = "sha256/" + Base64.getEncoder().encodeToString(ByteArray(32) { 2 })
        assertThrows(IllegalArgumentException::class.java) { PinPolicy("http://example.com/", setOf(a, b)) }
        assertThrows(IllegalArgumentException::class.java) { PinPolicy("https://example.com/", setOf(a)) }
        assertThrows(IllegalArgumentException::class.java) { PinPolicy("https://user@example.com/", setOf(a, b)) }
        assertThrows(IllegalArgumentException::class.java) { PinPolicy("https://example.com/", setOf(a, "sha256/not-base64")) }
        val source = mutableSetOf(a, b)
        val policy = PinPolicy("https://example.com/", source)
        source.clear()
        assertEquals(2, policy.pins.size)
        assertThrows(UnsupportedOperationException::class.java) { (policy.pins as MutableSet).clear() }
    }
}
