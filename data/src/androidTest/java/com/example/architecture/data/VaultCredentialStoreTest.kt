package com.example.architecture.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.foundation.AppResult
import com.example.architecture.network.Credentials
import com.example.architecture.security.AndroidSecretVault
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VaultCredentialStoreTest {
    @Test fun persistsPendingRotationAndPreventsLogoutResurrection() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val vault = AndroidSecretVault(context)
        val first = VaultCredentialStore(vault)
        val second = VaultCredentialStore(AndroidSecretVault(context))
        assertTrue(first.clear() is AppResult.Success)
        try {
            val original = Credentials.newSession("access-test", "refresh-test")
            assertTrue(first.set(original) is AppResult.Success)
            val pending = original.copy(refreshPending = true)
            assertEquals(true, (first.replaceIfCurrent(original, pending) as AppResult.Success).value)
            assertEquals(pending, (second.read() as AppResult.Success).value)
            assertTrue(second.set(original) is AppResult.Failure)
            assertEquals(pending, (second.read() as AppResult.Success).value)
            assertTrue(second.clear() is AppResult.Success)
            val replacement = Credentials.newSession("other-access", "other-refresh")
            assertEquals(false, (first.replaceSessionIfCurrent(pending, replacement) as AppResult.Success).value)
            assertTrue(second.set(replacement) is AppResult.Success)
            val rotated = Credentials(original.session, UUID.randomUUID(), "new-access", "new-refresh")
            assertEquals(false, (first.replaceIfCurrent(pending, rotated) as AppResult.Success).value)
            assertEquals(replacement, (first.read() as AppResult.Success).value)
        } finally { first.clear() }
    }
}
