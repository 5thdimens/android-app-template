package com.example.architecture.data

import android.content.Context
import com.example.architecture.foundation.AppResult
import com.example.architecture.network.*
import com.example.architecture.security.AndroidSecretVault
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Synthetic credentials and loopback-only transport; never included in release. */
internal fun createSyncUploader(context: Context): SyncUploader = DebugSyncUploader(context)

private class DebugSyncUploader(context: Context) : SyncUploader {
    private val store = VaultCredentialStore(AndroidSecretVault(context), "debug-sync-session")
    private val transport = LocalTestAuthTransport()
    private val client = AuthenticatedClient(store, transport)

    override suspend fun upload(row: LocationRow): Int {
        ensureDemoSession()
        val startingSession = when (val result = store.read()) {
            is AppResult.Failure -> throw IOException("Test session unavailable")
            is AppResult.Success -> result.value?.session ?: throw IOException("Test session missing")
        }
        val payload = JSONObject().put("id", row.id).put("latitude", row.latitude).put("longitude", row.longitude)
            .put("recordedAtMillis", row.recordedAtMillis).toString().toByteArray(Charsets.UTF_8)
        val id = try { UUID.fromString(row.id).takeIf { it.toString() == row.id } } catch (_: IllegalArgumentException) { null }
            ?: return 422
        val request = NetworkRequest(HttpMethod.POST, "/locations", payload, id)
        var result = client.execute(request)
        if (needsDemoSignIn(result)) {
            renewDemoSession(startingSession)
            result = client.execute(request)
        }
        return when (result) {
            is AppResult.Success -> result.value.status
            is AppResult.Failure -> if (needsDemoSignIn(result)) 401 else throw IOException("Test sync unavailable")
        }
    }

    private suspend fun ensureDemoSession() = sessionMutex.withLock {
        when (val existing = store.read()) {
            is AppResult.Failure -> throw IOException("Test session unavailable")
            is AppResult.Success -> if (existing.value == null) {
                if (store.set(Credentials.newSession("expired-test-access", "test-refresh-0")) !is AppResult.Success)
                    throw IOException("Cannot initialize test session")
            }
        }
    }
    private suspend fun renewDemoSession(expectedSession: UUID) = sessionMutex.withLock {
        val current = when (val result = store.read()) {
            is AppResult.Failure -> throw IOException("Test session unavailable")
            is AppResult.Success -> result.value ?: throw IOException("Test session was cleared")
        }
        if (current.session != expectedSession) return@withLock
        val tokens = when (val result = transport.createDemoSession()) {
            is AppResult.Failure -> throw IOException("Test sign-in unavailable")
            is AppResult.Success -> result.value
        }
        val credentials = try { Credentials.newSession(tokens.accessToken, tokens.refreshToken) }
        catch (_: IllegalArgumentException) { throw IOException("Invalid test sign-in response") }
        val updated = store.replaceSessionIfCurrent(current, credentials)
        if (updated !is AppResult.Success || !updated.value) throw IOException("Test session changed during sign-in")
    }
    private fun needsDemoSignIn(result: AppResult<NetworkResponse>) = when (result) {
        is AppResult.Success -> result.value.status == 401
        is AppResult.Failure -> result.error.code in setOf("AUTH_REQUIRED", "AUTH_SESSION_CHANGED", "AUTH_REFRESH_INDETERMINATE", "AUTH_INVALID_REFRESH_RESPONSE")
    }
    private companion object { val sessionMutex = Mutex() }
}
