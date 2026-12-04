package com.example.architecture.data

import com.example.architecture.domain.OperationalFlags
import com.example.architecture.domain.RemoteConfigSource
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Debug-only loopback test endpoint; release builds never contain this adapter. */
class LocalTestConfigSource : RemoteConfigSource {
    override suspend fun fetch(): OperationalFlags? = withContext(Dispatchers.IO) {
        val connection = URL("http://127.0.0.1:8765/config").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 3_000
            connection.readTimeout = 3_000
            connection.useCaches = false
            when (connection.responseCode) {
                204 -> null
                200 -> {
                    val bytes = connection.inputStream.use { input ->
                        val buffer = ByteArray(4097)
                        var count = 0
                        while (count < buffer.size) {
                            val read = input.read(buffer, count, buffer.size - count)
                            if (read < 0) break
                            count += read
                        }
                        if (count > 4096) throw IOException("Configuration too large")
                        buffer.copyOf(count)
                    }
                    val json = JSONObject(String(bytes, Charsets.UTF_8))
                    val tracking = json.opt("trackingEnabled")
                    val jobs = json.opt("jobsEnabled")
                    if (tracking !is Boolean || jobs !is Boolean) throw IOException("Invalid configuration")
                    OperationalFlags(tracking, jobs)
                }
                else -> throw IOException("Configuration endpoint unavailable")
            }
        } finally { connection.disconnect() }
    }
}
