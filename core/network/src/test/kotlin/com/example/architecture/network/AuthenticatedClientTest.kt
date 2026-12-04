package com.example.architecture.network

import com.example.architecture.foundation.*
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AuthenticatedClientTest {
    @Test fun concurrentUnauthorizedRequestsShareOneRotation() = runTest {
        val store = MemoryStore(Credentials.newSession("old-access", "old-refresh"))
        val allOldRequests = CompletableDeferred<Unit>()
        var oldCount = 0
        var refreshCount = 0
        val transport = object : AuthTransport {
            override suspend fun execute(request: NetworkRequest, accessToken: String): AppResult<NetworkResponse> {
                if (accessToken == "old-access") {
                    oldCount++
                    if (oldCount == 5) allOldRequests.complete(Unit)
                    allOldRequests.await()
                    return AppResult.Success(NetworkResponse(401))
                }
                assertEquals("new-access", accessToken)
                return AppResult.Success(NetworkResponse(200))
            }
            override suspend fun refresh(refreshToken: String): AppResult<RefreshedTokens> {
                refreshCount++
                assertEquals("old-refresh", refreshToken)
                yield()
                return AppResult.Success(RefreshedTokens("new-access", "new-refresh"))
            }
        }
        val clients = (1..5).map { AuthenticatedClient(store, transport) }
        val responses = clients.map { client -> async { client.execute(NetworkRequest(HttpMethod.GET, "/items")) } }.awaitAll()
        assertEquals(1, refreshCount)
        assertTrue(responses.all { it is AppResult.Success && it.value.status == 200 })
        assertEquals("new-refresh", (store.read() as AppResult.Success).value!!.refreshToken)
        assertFalse((store.read() as AppResult.Success).value!!.refreshPending)
    }

    @Test fun unsafePostIsNotReplayedAndKeyedPostRetriesOnlyOnce() = runTest {
        val store = MemoryStore(Credentials.newSession("old", "refresh"))
        var calls = 0; var rotations = 0
        val transport = object : AuthTransport {
            override suspend fun execute(request: NetworkRequest, accessToken: String): AppResult<NetworkResponse> { calls++; return AppResult.Success(NetworkResponse(401)) }
            override suspend fun refresh(refreshToken: String): AppResult<RefreshedTokens> { rotations++; return AppResult.Success(RefreshedTokens("new", "new-refresh")) }
        }
        val client = AuthenticatedClient(store, transport)
        assertEquals(401, (client.execute(NetworkRequest(HttpMethod.POST, "/create")) as AppResult.Success).value.status)
        assertEquals(0, rotations); assertEquals(1, calls)
        assertEquals(401, (client.execute(NetworkRequest(HttpMethod.POST, "/create", idempotencyKey = UUID.randomUUID())) as AppResult.Success).value.status)
        assertEquals(1, rotations); assertEquals(3, calls)
    }

    @Test fun interruptedRefreshRequiresNewSessionAfterRestart() = runTest {
        val store = MemoryStore(Credentials.newSession("old", "refresh"))
        var rotations = 0
        val transport = object : AuthTransport {
            override suspend fun execute(request: NetworkRequest, accessToken: String) = AppResult.Success(NetworkResponse(401))
            override suspend fun refresh(refreshToken: String): AppResult<RefreshedTokens> { rotations++; throw IOException("outcome unknown") }
        }
        val request = NetworkRequest(HttpMethod.GET, "/items")
        val first = AuthenticatedClient(store, transport).execute(request) as AppResult.Failure
        assertEquals("AUTH_REFRESH_INDETERMINATE", first.error.code)
        assertTrue((store.read() as AppResult.Success).value!!.refreshPending)
        val afterRestart = AuthenticatedClient(store, transport).execute(request) as AppResult.Failure
        assertEquals("AUTH_REFRESH_INDETERMINATE", afterRestart.error.code)
        assertEquals(1, rotations)
    }

    @Test fun cancellationLeavesDurablePendingMarker() = runTest {
        val store = MemoryStore(Credentials.newSession("old", "refresh"))
        val entered = CompletableDeferred<Unit>()
        val transport = object : AuthTransport {
            override suspend fun execute(request: NetworkRequest, accessToken: String) = AppResult.Success(NetworkResponse(401))
            override suspend fun refresh(refreshToken: String): AppResult<RefreshedTokens> {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        val request = async { AuthenticatedClient(store, transport).execute(NetworkRequest(HttpMethod.GET, "/items")) }
        entered.await()
        request.cancelAndJoin()
        assertTrue((store.read() as AppResult.Success).value!!.refreshPending)
        val afterRestart = AuthenticatedClient(store, transport).execute(NetworkRequest(HttpMethod.GET, "/items")) as AppResult.Failure
        assertEquals("AUTH_REFRESH_INDETERMINATE", afterRestart.error.code)
    }

    @Test fun logoutAndNewLoginCannotBeOverwrittenByOldRefresh() = runTest {
        val store = MemoryStore(Credentials.newSession("old", "refresh"))
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        var calls = 0
        val transport = object : AuthTransport {
            override suspend fun execute(request: NetworkRequest, accessToken: String): AppResult<NetworkResponse> { calls++; return AppResult.Success(NetworkResponse(401)) }
            override suspend fun refresh(refreshToken: String): AppResult<RefreshedTokens> {
                entered.complete(Unit); release.await(); return AppResult.Success(RefreshedTokens("obsolete", "obsolete-refresh"))
            }
        }
        val oldRequest = async { AuthenticatedClient(store, transport).execute(NetworkRequest(HttpMethod.GET, "/items")) }
        entered.await()
        store.clear()
        val replacement = Credentials.newSession("different-user", "different-refresh")
        store.set(replacement)
        release.complete(Unit)
        assertEquals("AUTH_SESSION_CHANGED", (oldRequest.await() as AppResult.Failure).error.code)
        assertEquals(replacement, (store.read() as AppResult.Success).value)
        assertEquals(1, calls)
    }

    @Test fun responseFromPreviousSessionIsNotDeliveredAfterLogout() = runTest {
        val store = MemoryStore(Credentials.newSession("old", "refresh"))
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val transport = object : AuthTransport {
            override suspend fun execute(request: NetworkRequest, accessToken: String): AppResult<NetworkResponse> {
                entered.complete(Unit); release.await(); return AppResult.Success(NetworkResponse(200))
            }
            override suspend fun refresh(refreshToken: String): AppResult<RefreshedTokens> = error("unexpected refresh")
        }
        val request = async { AuthenticatedClient(store, transport).execute(NetworkRequest(HttpMethod.GET, "/items")) }
        entered.await()
        store.clear(); store.set(Credentials.newSession("new-user", "new-refresh"))
        release.complete(Unit)
        assertEquals("AUTH_SESSION_CHANGED", (request.await() as AppResult.Failure).error.code)
    }

    @Test fun valuesAreRedactedAndRequestBodyIsCopied() {
        val credentials = Credentials.newSession("secret-access", "secret-refresh")
        assertFalse(credentials.toString().contains("secret"))
        assertFalse(RefreshedTokens("secret", "secret").toString().contains("secret"))
        val bytes = byteArrayOf(1, 2)
        val request = NetworkRequest(HttpMethod.POST, "/secret", bytes, UUID.randomUUID())
        bytes[0] = 9
        request.body()[1] = 9
        assertArrayEquals(byteArrayOf(1, 2), request.body())
        assertFalse(request.toString().contains("/secret"))
    }

    private class MemoryStore(initial: Credentials?) : CredentialStore {
        private val mutex = Mutex()
        private var current = initial
        override suspend fun read(): AppResult<Credentials?> = mutex.withLock { AppResult.Success(current) }
        override suspend fun set(value: Credentials): AppResult<Unit> = mutex.withLock { current = value; AppResult.Success(Unit) }
        override suspend fun replaceIfCurrent(expected: Credentials, value: Credentials): AppResult<Boolean> = mutex.withLock {
            if (current == expected) { current = value; AppResult.Success(true) } else AppResult.Success(false)
        }
        override suspend fun replaceSessionIfCurrent(expected: Credentials, value: Credentials): AppResult<Boolean> = mutex.withLock {
            if (current == expected) { current = value; AppResult.Success(true) } else AppResult.Success(false)
        }
        override suspend fun clear(): AppResult<Unit> = mutex.withLock { current = null; AppResult.Success(Unit) }
    }
}
