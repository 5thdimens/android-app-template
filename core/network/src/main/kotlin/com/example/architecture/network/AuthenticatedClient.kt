package com.example.architecture.network

import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Tokens never appear in generated string representations. */
data class Credentials(val session: UUID, val revision: UUID, val accessToken: String, val refreshToken: String, val refreshPending: Boolean = false) {
    init { require(validToken(accessToken) && validToken(refreshToken)) }
    override fun toString() = "Credentials([redacted])"
    companion object {
        fun newSession(accessToken: String, refreshToken: String) = Credentials(UUID.randomUUID(), UUID.randomUUID(), accessToken, refreshToken)
        private fun validToken(token: String) = token.length in 1..4096 && token.all { it in '!'..'~' }
    }
}
data class RefreshedTokens(val accessToken: String, val refreshToken: String) {
    override fun toString() = "RefreshedTokens([redacted])"
}

/** All mutations, including logout, must use this store's atomic operations. */
interface CredentialStore {
    suspend fun read(): AppResult<Credentials?>
    suspend fun set(value: Credentials): AppResult<Unit>
    suspend fun replaceIfCurrent(expected: Credentials, value: Credentials): AppResult<Boolean>
    suspend fun replaceSessionIfCurrent(expected: Credentials, value: Credentials): AppResult<Boolean>
    suspend fun clear(): AppResult<Unit>
}

enum class HttpMethod { GET, HEAD, POST }
class NetworkRequest(val method: HttpMethod, val path: String, body: ByteArray = byteArrayOf(), val idempotencyKey: UUID? = null) {
    private val payload = body.copyOf()
    init {
        require(path.startsWith('/') && !path.startsWith("//") && !path.contains('#') && !path.contains('\\') && path.length <= 2048)
        require(path.none { it <= ' ' || it == '\u007f' })
        require(payload.size <= 1_048_576)
        require(method == HttpMethod.POST || payload.isEmpty())
    }
    fun body(): ByteArray = payload.copyOf()
    /** POST replay is safe only when the server contract actually honors this key. */
    val replayable: Boolean get() = method == HttpMethod.GET || method == HttpMethod.HEAD || idempotencyKey != null
    override fun toString() = "NetworkRequest(method=$method, [redacted])"
}
class NetworkResponse(val status: Int, body: ByteArray = byteArrayOf()) {
    private val payload = body.copyOf()
    init { require(status in 100..599 && payload.size <= 1_048_576) }
    fun body(): ByteArray = payload.copyOf()
    override fun toString() = "NetworkResponse(status=$status, [redacted])"
}
interface AuthTransport {
    suspend fun execute(request: NetworkRequest, accessToken: String): AppResult<NetworkResponse>
    suspend fun refresh(refreshToken: String): AppResult<RefreshedTokens>
}

/** One refresh per rejected revision; a request is replayed at most once. */
class AuthenticatedClient(
    private val store: CredentialStore,
    private val transport: AuthTransport,
) {
    // The app runs one authenticated session per process. Sharing the lock also
    // coordinates independently constructed clients using that session.
    private companion object { val refreshMutex = Mutex() }

    suspend fun execute(request: NetworkRequest): AppResult<NetworkResponse> {
        val original = when (val result = store.read()) {
            is AppResult.Failure -> return result
            is AppResult.Success -> result.value ?: return authFailure("AUTH_REQUIRED")
        }
        val usable = if (original.refreshPending) {
            when (val result = awaitPending(original)) {
                is AppResult.Failure -> return result
                is AppResult.Success -> result.value
            }
        } else original
        val first = safeTransport { transport.execute(request, usable.accessToken) }
        if (first !is AppResult.Success) return first
        when (val active = currentSession(usable.session)) {
            is AppResult.Failure -> return active
            is AppResult.Success -> Unit
        }
        if (first.value.status != 401 || !request.replayable) return first
        val renewed = when (val result = refresh(usable)) {
            is AppResult.Failure -> return result
            is AppResult.Success -> result.value
        }
        val active = when (val result = currentSession(renewed.session)) {
            is AppResult.Failure -> return result
            is AppResult.Success -> result.value
        }
        val available = if (active.refreshPending) {
            when (val result = awaitPending(active)) {
                is AppResult.Failure -> return result
                is AppResult.Success -> result.value
            }
        } else active
        val second = safeTransport { transport.execute(request, available.accessToken) }
        if (second !is AppResult.Success) return second
        return when (val result = currentSession(available.session)) {
            is AppResult.Failure -> result
            is AppResult.Success -> second
        }
    }

    private suspend fun currentSession(session: UUID): AppResult<Credentials> = when (val result = store.read()) {
        is AppResult.Failure -> result
        is AppResult.Success -> result.value?.takeIf { it.session == session }?.let { AppResult.Success(it) }
            ?: authFailure("AUTH_SESSION_CHANGED")
    }

    private suspend fun refresh(rejected: Credentials): AppResult<Credentials> = refreshMutex.withLock {
        val current = when (val result = store.read()) {
            is AppResult.Failure -> return@withLock result
            is AppResult.Success -> result.value ?: return@withLock authFailure("AUTH_SESSION_CHANGED")
        }
        if (current.session != rejected.session) return@withLock authFailure("AUTH_SESSION_CHANGED")
        if (current.revision != rejected.revision && !current.refreshPending) return@withLock AppResult.Success(current)
        if (current.refreshPending) return@withLock authFailure("AUTH_REFRESH_INDETERMINATE")
        val pending = current.copy(refreshPending = true)
        when (val marked = store.replaceIfCurrent(current, pending)) {
            is AppResult.Failure -> return@withLock marked
            is AppResult.Success -> if (!marked.value) return@withLock authFailure("AUTH_SESSION_CHANGED")
        }
        // If this call is interrupted or its outcome is ambiguous, the persisted marker
        // prevents automatic reuse of a refresh token that the server may have rotated.
        val tokens = when (val result = safeTransport { transport.refresh(current.refreshToken) }) {
            is AppResult.Failure -> return@withLock authFailure("AUTH_REFRESH_INDETERMINATE")
            is AppResult.Success -> result.value
        }
        val replacement = try { Credentials(current.session, UUID.randomUUID(), tokens.accessToken, tokens.refreshToken) }
        catch (_: IllegalArgumentException) { return@withLock authFailure("AUTH_INVALID_REFRESH_RESPONSE") }
        when (val updated = store.replaceIfCurrent(pending, replacement)) {
            is AppResult.Failure -> updated
            is AppResult.Success -> if (updated.value) AppResult.Success(replacement)
            else authFailure("AUTH_SESSION_CHANGED")
        }
    }

    private suspend fun awaitPending(original: Credentials): AppResult<Credentials> = refreshMutex.withLock {
        when (val latest = store.read()) {
            is AppResult.Failure -> latest
            is AppResult.Success -> {
                val value = latest.value
                if (value == null || value.session != original.session) authFailure("AUTH_SESSION_CHANGED")
                else if (value.refreshPending) authFailure("AUTH_REFRESH_INDETERMINATE")
                else AppResult.Success(value)
            }
        }
    }

    private suspend fun <T> safeTransport(block: suspend () -> AppResult<T>): AppResult<T> = try { block() }
    catch (e: CancellationException) { throw e }
    catch (_: java.io.IOException) { AppResult.Failure(AppError.Network("NETWORK_UNAVAILABLE", true)) }
    catch (_: Exception) { AppResult.Failure(AppError.System("NETWORK_ADAPTER_FAILED")) }
    private fun authFailure(code: String): AppResult.Failure = AppResult.Failure(AppError.Network(code, false))
}
