package com.example.architecture.data

import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import com.example.architecture.network.*
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Synthetic loopback authentication service for debug tests only. */
class LocalTestAuthTransport : AuthTransport {
    override suspend fun execute(request: NetworkRequest, accessToken: String): AppResult<NetworkResponse> = io {
        require((request.path == "/auth/protected" && request.method == HttpMethod.GET) ||
            (request.path == "/locations" && request.method == HttpMethod.POST && request.idempotencyKey != null))
        val connection = open(request.path)
        try {
            connection.setRequestProperty("Authorization", "Bearer $accessToken")
            when (request.method) {
                HttpMethod.GET -> connection.requestMethod = "GET"
                HttpMethod.POST -> {
                    connection.requestMethod = "POST"
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json")
                    connection.setRequestProperty("Idempotency-Key", request.idempotencyKey.toString())
                    connection.outputStream.use { it.write(request.body()) }
                }
                else -> throw IllegalArgumentException("Unsupported test request")
            }
            NetworkResponse(connection.responseCode)
        } finally { connection.disconnect() }
    }
    override suspend fun refresh(refreshToken: String): AppResult<RefreshedTokens> = io {
        requestTokens("/auth/refresh", JSONObject().put("refreshToken", refreshToken))
    }
    suspend fun createDemoSession(): AppResult<RefreshedTokens> = io {
        requestTokens("/auth/test-session", JSONObject())
    }
    private fun requestTokens(path: String, payload: JSONObject): RefreshedTokens {
        val connection = open(path)
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            val body = payload.toString().toByteArray(Charsets.UTF_8)
            connection.outputStream.use { it.write(body) }
            if (connection.responseCode != 200) throw IOException("Test authentication unavailable")
            val bytes = connection.inputStream.use { input ->
                val result = ByteArray(8193)
                var count = 0
                while (count < result.size) {
                    val n = input.read(result, count, result.size - count)
                    if (n < 0) break
                    count += n
                }
                if (count > 8192) throw IOException("Authentication response too large")
                result.copyOf(count)
            }
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            val access = json.opt("accessToken") as? String ?: throw IOException("Invalid authentication response")
            val refresh = json.opt("refreshToken") as? String ?: throw IOException("Invalid authentication response")
            return RefreshedTokens(access, refresh)
        } finally { connection.disconnect() }
    }
    private fun open(path: String) = (URL("http://127.0.0.1:8765$path").openConnection() as HttpURLConnection).apply {
        connectTimeout = 3000
        readTimeout = 3000
        instanceFollowRedirects = false
        useCaches = false
    }
    private suspend fun <T> io(action: () -> T): AppResult<T> = withContext(Dispatchers.IO) {
        try { AppResult.Success(action()) }
        catch (e: CancellationException) { throw e }
        catch (_: IOException) { AppResult.Failure(AppError.Network("LOCAL_TEST_SERVICE_UNAVAILABLE", true)) }
        catch (_: Exception) { AppResult.Failure(AppError.System("LOCAL_TEST_SERVICE_FAILED")) }
    }
}
