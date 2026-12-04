package com.example.architecture.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.architecture.foundation.AppResult
import com.example.architecture.network.*
import kotlinx.coroutines.runBlocking
import okhttp3.CertificatePinner
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PinnedHttpsDeviceTest {
    @Test fun trustedPrimaryBackupAndMismatchOnAndroid() = runBlocking {
        val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("test-ca").build()
        val leaf = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").signedBy(ca).build()
        val backup = HeldCertificate.Builder().commonName("backup").build()
        val other = HeldCertificate.Builder().commonName("other").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(leaf, ca.certificate).build()
        val trusted = HandshakeCertificates.Builder().addTrustedCertificate(ca.certificate).build()
        val base = OkHttpClient.Builder().sslSocketFactory(trusted.sslSocketFactory(), trusted.trustManager).build()
        val server = MockWebServer()
        server.useHttps(serverTls.sslSocketFactory(), false)
        server.start()
        try {
            val origin = "https://localhost:${server.port}/"
            val livePin = CertificatePinner.pin(leaf.certificate)
            val backupPin = CertificatePinner.pin(backup.certificate)
            val otherPin = CertificatePinner.pin(other.certificate)
            // The test-only constructor preserves production's system-trust-only public API.
            val constructor = PinnedHttpsClient::class.java.getDeclaredConstructor(PinPolicy::class.java, OkHttpClient::class.java)
            constructor.isAccessible = true
            fun client(pins: Set<String>): PinnedHttpsClient = constructor.newInstance(PinPolicy(origin, pins), base)
            server.enqueue(MockResponse().setResponseCode(200))
            assertEquals(200, (client(setOf(livePin, backupPin)).execute(NetworkRequest(HttpMethod.GET, "/")) as AppResult.Success).value.status)
            server.enqueue(MockResponse().setResponseCode(204))
            assertEquals(204, (client(setOf(otherPin, livePin)).execute(NetworkRequest(HttpMethod.GET, "/")) as AppResult.Success).value.status)
            val denied = client(setOf(otherPin, backupPin)).execute(NetworkRequest(HttpMethod.GET, "/")) as AppResult.Failure
            assertEquals("TLS_VERIFICATION_FAILED", denied.error.code)
            val untrusted = PinnedHttpsClient(PinPolicy(origin, setOf(livePin, backupPin))).execute(NetworkRequest(HttpMethod.GET, "/")) as AppResult.Failure
            assertEquals("TLS_VERIFICATION_FAILED", untrusted.error.code)
        } finally { server.shutdown() }
    }
}
