package com.example.architecture.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.foundation.AppResult
import com.example.architecture.network.*
import com.example.architecture.security.AndroidSecretVault
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalTestAuthTransportTest {
    @Test fun concurrentRequestsRefreshAgainstLocalService() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("authServer") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = VaultCredentialStore(AndroidSecretVault(context))
        assertTrue(store.clear() is AppResult.Success)
        try {
            assertTrue(store.set(Credentials.newSession("expired-test-access", "test-refresh-0")) is AppResult.Success)
            val clients = (1..5).map { AuthenticatedClient(store, LocalTestAuthTransport()) }
            val responses = clients.map { client -> async { client.execute(NetworkRequest(HttpMethod.GET, "/auth/protected")) } }.awaitAll()
            assertTrue(responses.all { it is AppResult.Success && it.value.status == 200 })
            val updated = (store.read() as AppResult.Success).value!!
            assertFalse(updated.refreshPending)
            assertNotEquals("test-refresh-0", updated.refreshToken)
        } finally { store.clear() }
    }
}
