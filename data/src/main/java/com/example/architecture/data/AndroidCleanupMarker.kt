package com.example.architecture.data

import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import com.example.architecture.session.CleanupMarker
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Small fsynced marker; an unreadable or incomplete marker never means "clean". */
class AndroidCleanupMarker(private val directory: File) : CleanupMarker {
    private val file get() = File(directory, "session-cleanup.marker")
    private fun related() = listOf(file, File("${file.path}.bak"), File("${file.path}.new"))
    override suspend fun pending(): AppResult<Boolean> = guarded { readPending() }
    override suspend fun begin(): AppResult<Unit> = guarded {
        ensureDirectory()
        if (!readPending()) {
            val atomic = AtomicFile(file)
            val stream = atomic.startWrite()
            try { stream.write(CONTENTS); atomic.finishWrite(stream) }
            catch (e: Exception) { atomic.failWrite(stream); throw e }
            syncDirectory()
            if (!readPending()) throw IOException("Cleanup marker did not persist")
        }
    }
    override suspend fun finish(): AppResult<Unit> = guarded {
        if (!directory.exists()) return@guarded
        ensureDirectory()
        // Validate before deletion; corrupted state must never silently become clean.
        if (!readPending()) return@guarded
        AtomicFile(file).delete()
        if (related().any { it.exists() || Files.isSymbolicLink(it.toPath()) }) throw IOException("Cannot remove cleanup marker")
        syncDirectory()
    }
    private fun readPending(): Boolean {
        if (!directory.exists()) return false
        ensureDirectory()
        val files = related()
        if (files.any { Files.isSymbolicLink(it.toPath()) }) throw IOException("Invalid cleanup marker")
        if (files.none { it.exists() }) return false
        val bytes = AtomicFile(file).openRead().use { input ->
            if (input.channel.size() != CONTENTS.size.toLong()) throw IOException("Invalid cleanup marker size")
            input.readBytes()
        }
        if (!bytes.contentEquals(CONTENTS)) throw IOException("Invalid cleanup marker")
        return true
    }
    private fun ensureDirectory() {
        if (Files.isSymbolicLink(directory.toPath())) throw IOException("Invalid cleanup directory")
        if (!directory.isDirectory) {
            val parent = directory.parentFile ?: throw IOException("Missing cleanup directory parent")
            if (!parent.isDirectory || !directory.mkdir()) throw IOException("Cannot create cleanup directory")
            syncDirectory(parent)
        }
    }
    private fun syncDirectory(path: File = directory) {
        val fd = Os.open(path.absolutePath, OsConstants.O_RDONLY, 0)
        try { Os.fsync(fd) } finally { Os.close(fd) }
    }
    private suspend fun <T> guarded(action: () -> T): AppResult<T> = withContext(Dispatchers.IO) {
        mutex.withLock {
            try { AppResult.Success(action()) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { AppResult.Failure(AppError.System("SESSION_MARKER_FAILED")) }
        }
    }
    private companion object {
        val mutex = Mutex()
        val CONTENTS = byteArrayOf(0x53, 0x43, 0x4c, 0x01)
    }
}
