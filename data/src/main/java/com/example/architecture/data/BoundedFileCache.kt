package com.example.architecture.data

import android.util.AtomicFile
import com.example.architecture.domain.FileCachePort
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Bounded, disposable cache. It is not suitable for secrets or authoritative records. */
class BoundedFileCache(private val directory: File, private val maxBytes: Long, private val maxEntries: Int) : FileCachePort {
    init { require(maxBytes > 0 && maxBytes <= Int.MAX_VALUE && maxEntries > 0) }

    override suspend fun get(key: String): AppResult<ByteArray?> = guarded("CACHE_READ_FAILED") {
        val file = entry(key)
        prepare()
        if (!file.exists()) return@guarded null
        ensureRegular(file)
        if (file.length() > maxBytes) { delete(file); return@guarded null }
        val value = file.inputStream().use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) return@use null
                output.write(buffer, 0, read)
            }
            output.toByteArray()
        }
        if (value == null) { delete(file); return@guarded null }
        touch(file)
        value
    }

    override suspend fun put(key: String, value: ByteArray): AppResult<Unit> {
        if (value.size.toLong() > maxBytes) return AppResult.Failure(AppError.Business("CACHE_ENTRY_TOO_LARGE"))
        return guarded("CACHE_WRITE_FAILED") {
            val target = entry(key)
            prepare()
            if (target.exists() || Files.isSymbolicLink(target.toPath())) { ensureRegular(target); delete(target) }
            val entries = entries().sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name }).toMutableList()
            var total = entries.sumOf { it.length() }
            while (entries.isNotEmpty() && (total > maxBytes - value.size || entries.size >= maxEntries)) {
                val oldest = entries.removeAt(0)
                total -= oldest.length()
                delete(oldest)
            }
            val atomic = AtomicFile(target)
            val output = atomic.startWrite()
            try { output.write(value); atomic.finishWrite(output) }
            catch (e: Exception) { atomic.failWrite(output); throw e }
            touch(target)
        }
    }

    override suspend fun remove(key: String): AppResult<Unit> = guarded("CACHE_REMOVE_FAILED") {
        val target = entry(key)
        prepare()
        if (target.exists() || Files.isSymbolicLink(target.toPath())) { ensureRegular(target); delete(target) }
    }

    override suspend fun clear(): AppResult<Unit> = guarded("CACHE_CLEAR_FAILED") {
        prepare()
        entries().forEach(::delete)
    }

    private fun entry(key: String): File {
        require(key.isNotEmpty() && key.length <= 256) { "Invalid cache key" }
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val name = digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return File(directory, "$name.cache")
    }

    private fun prepare() {
        if (Files.isSymbolicLink(directory.toPath())) throw IOException("Cache directory is a symlink")
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create cache directory")
        val files = directory.listFiles() ?: throw IOException("Cannot inspect cache directory")
        // A cache is disposable; unfinished atomic writes can be discarded on recovery.
        files.filter { TEMP_NAME.matches(it.name) }.forEach { ensureRegular(it); delete(it) }
        val entries = entries().sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name }).toMutableList()
        var total = entries.sumOf { it.length() }
        while (entries.isNotEmpty() && (total > maxBytes || entries.size > maxEntries)) {
            val oldest = entries.removeAt(0)
            total -= oldest.length()
            delete(oldest)
        }
    }

    private fun entries(): List<File> {
        val files = directory.listFiles() ?: throw IOException("Cannot inspect cache directory")
        return files.filter { ENTRY_NAME.matches(it.name) }.onEach(::ensureRegular)
    }

    private fun ensureRegular(file: File) {
        if (Files.isSymbolicLink(file.toPath()) || !file.isFile) throw IOException("Invalid cache entry")
    }
    private fun delete(file: File) { if (!file.delete() && file.exists()) throw IOException("Cannot remove cache entry") }
    private fun touch(file: File) {
        val previous = entries().asSequence().filter { it != file }.maxOfOrNull { it.lastModified() } ?: 0L
        val timestamp = maxOf(System.currentTimeMillis(), if (previous == Long.MAX_VALUE) previous else previous + 1)
        if (!file.setLastModified(timestamp)) throw IOException("Cannot update cache recency")
    }
    private suspend fun <T> guarded(code: String, action: () -> T): AppResult<T> = withContext(Dispatchers.IO) {
        mutex.withLock {
            try { AppResult.Success(action()) } catch (e: Exception) { AppResult.Failure(AppError.System(code, e)) }
        }
    }
    companion object {
        private val mutex = Mutex()
        private val ENTRY_NAME = Regex("[a-f0-9]{64}\\.cache")
        private val TEMP_NAME = Regex("[a-f0-9]{64}\\.cache\\.(new|bak)")
    }
}
