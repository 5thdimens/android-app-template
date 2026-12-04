package com.example.architecture.network

import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.Collections
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CertificatePinner
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** A fixed HTTPS origin and at least one distinct backup SHA-256 public-key pin. */
class PinPolicy(origin: String, pins: Set<String>) {
    internal val url: HttpUrl = origin.toHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid HTTPS origin")
    val pins: Set<String> = Collections.unmodifiableSet(LinkedHashSet(pins))
    init {
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.encodedPath == "/" && url.query == null && url.fragment == null)
        require(this.pins.size >= 2)
        this.pins.forEach { pin ->
            require(pin.startsWith("sha256/"))
            val encoded = pin.removePrefix("sha256/")
            val digest = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { throw IllegalArgumentException("Invalid pin") }
            require(digest.size == 32 && Base64.getEncoder().encodeToString(digest) == encoded)
        }
    }
    override fun toString() = "PinPolicy(host=${url.host}, pins=${pins.size})"
}

/** Normal platform trust and hostname validation remain mandatory in addition to pinning. */
class PinnedHttpsClient internal constructor(private val policy: PinPolicy, base: OkHttpClient) {
    private val client: OkHttpClient = base.newBuilder()
        .certificatePinner(CertificatePinner.Builder().add(policy.url.host, *policy.pins.toTypedArray()).build())
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS)
        .build()

    constructor(policy: PinPolicy) : this(policy, OkHttpClient())

    suspend fun execute(request: NetworkRequest, accessToken: String? = null): AppResult<NetworkResponse> = withContext(Dispatchers.IO) {
        try {
            if (accessToken != null) require(accessToken.length in 1..4096 && accessToken.all { it in '!'..'~' })
            val target = policy.url.resolve(request.path) ?: throw IllegalArgumentException("Invalid request path")
            require(target.isHttps && target.host == policy.url.host && target.port == policy.url.port && target.username.isEmpty() && target.password.isEmpty() && target.fragment == null)
            val builder = Request.Builder().url(target)
            if (accessToken != null) builder.header("Authorization", "Bearer $accessToken")
            request.idempotencyKey?.let { builder.header("Idempotency-Key", it.toString()) }
            when (request.method) {
                HttpMethod.GET -> builder.get()
                HttpMethod.HEAD -> builder.head()
                HttpMethod.POST -> builder.post(request.body().toRequestBody("application/octet-stream".toMediaType()))
            }
            client.newCall(builder.build()).execute().use { response ->
                val stream = response.body?.byteStream()
                val bytes = if (stream == null) byteArrayOf() else stream.use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_RESPONSE_BYTES) throw ResponseTooLarge()
                        output.write(buffer, 0, read)
                    }
                    output.toByteArray()
                }
                AppResult.Success(NetworkResponse(response.code, bytes))
            }
        } catch (e: CancellationException) { throw e }
        catch (_: ResponseTooLarge) { AppResult.Failure(AppError.Network("RESPONSE_TOO_LARGE", false)) }
        catch (_: SSLException) { AppResult.Failure(AppError.Network("TLS_VERIFICATION_FAILED", false)) }
        catch (_: IOException) { AppResult.Failure(AppError.Network("NETWORK_UNAVAILABLE", true)) }
        catch (_: IllegalArgumentException) { AppResult.Failure(AppError.Business("INVALID_NETWORK_REQUEST")) }
    }
    private class ResponseTooLarge : IOException()
    private companion object { const val MAX_RESPONSE_BYTES = 1_048_576 }
}
