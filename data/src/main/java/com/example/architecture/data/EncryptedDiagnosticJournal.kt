package com.example.architecture.data

import android.util.AtomicFile
import com.example.architecture.domain.SecretVaultPort
import com.example.architecture.foundation.*
import java.io.*
import java.nio.file.Files
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Bounded authenticated-encryption journal for typed diagnostics, not authoritative user data. */
class EncryptedDiagnosticJournal(
    private val directory: File,
    private val vault: SecretVaultPort,
    private val segmentBytes: Int = 32 * 1024,
    private val segmentCount: Int = 3,
) {
    init { require(segmentBytes in 128..1_048_576 && segmentCount in 1..10) }

    suspend fun append(record: RecordedDiagnostic): AppResult<Unit> = guarded("DIAGNOSTIC_WRITE_FAILED") {
        prepare()
        val key = key(create = true) ?: throw IOException("Diagnostic key missing")
        try {
            // Authenticate all retained segments before writing or discarding any of them.
            val segments = (0 until segmentCount).map { readSegment(it, key) }
            val current = segments[0].orEmpty()
            val next = serialize(current + record)
            if (next.size <= segmentBytes) writeSegment(0, key, next)
            else {
                val single = serialize(listOf(record))
                if (single.size > segmentBytes) throw IOException("Diagnostic record too large")
                rotate()
                writeSegment(0, key, single)
            }
        } finally { key.fill(0) }
    }

    suspend fun readAll(): AppResult<List<RecordedDiagnostic>> = guarded("DIAGNOSTIC_READ_FAILED") {
        prepare()
        val key = key(create = false) ?: return@guarded emptyList()
        try { (segmentCount - 1 downTo 0).flatMap { readSegment(it, key).orEmpty() } }
        finally { key.fill(0) }
    }

    private suspend fun key(create: Boolean): ByteArray? {
        val stored = when (val result = vault.read(KEY_NAME)) {
            is AppResult.Success -> result.value
            is AppResult.Failure -> throw IOException("Diagnostic key unavailable")
        }
        if (stored != null) {
            if (stored.size != 32) { stored.fill(0); throw IOException("Invalid diagnostic key") }
            return stored
        }
        if (hasSegments()) throw IOException("Diagnostic key missing for existing logs")
        if (!create) return null
        val generated = ByteArray(32).also { SecureRandom().nextBytes(it) }
        if (vault.write(KEY_NAME, generated) !is AppResult.Success) {
            generated.fill(0); throw IOException("Could not store diagnostic key")
        }
        return generated
    }

    private fun prepare() {
        if (Files.isSymbolicLink(directory.toPath())) throw IOException("Invalid diagnostic directory")
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create diagnostic directory")
        val files = directory.listFiles() ?: throw IOException("Cannot inspect diagnostic directory")
        files.forEach { file ->
            val match = SEGMENT_NAME.matchEntire(file.name) ?: return@forEach
            val index = match.groupValues[1].toIntOrNull() ?: throw IOException("Invalid diagnostic segment")
            if (index !in 0 until segmentCount) throw IOException("Diagnostic segment outside configured range")
        }
    }
    private fun segment(index: Int) = File(directory, "events.$index")
    private fun related(file: File) = listOf(file, File("${file.path}.bak"), File("${file.path}.new"))
    private fun hasSegments(): Boolean = (directory.listFiles() ?: throw IOException("Cannot inspect diagnostic directory"))
        .any { SEGMENT_NAME.matches(it.name) }

    private fun readSegment(index: Int, key: ByteArray): List<RecordedDiagnostic>? {
        val file = segment(index)
        val associated = related(file)
        associated.forEach { if (Files.isSymbolicLink(it.toPath())) throw IOException("Invalid diagnostic file") }
        if (associated.none { it.exists() }) return null
        val encoded = AtomicFile(file).openRead().use { input ->
            val size = input.channel.size()
            if (size < HEADER.size + NONCE_SIZE + 16 || size > segmentBytes + HEADER.size + NONCE_SIZE + 16) throw IOException("Invalid diagnostic segment size")
            input.readBytes()
        }
        if (!encoded.copyOfRange(0, HEADER.size).contentEquals(HEADER)) throw IOException("Invalid diagnostic segment")
        val nonce = encoded.copyOfRange(HEADER.size, HEADER.size + NONCE_SIZE)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(HEADER)
        return deserialize(cipher.doFinal(encoded, HEADER.size + NONCE_SIZE, encoded.size - HEADER.size - NONCE_SIZE))
    }

    private fun writeSegment(index: Int, key: ByteArray, plain: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        cipher.updateAAD(HEADER)
        val nonce = cipher.iv
        if (nonce.size != NONCE_SIZE) throw IOException("Unexpected diagnostic nonce")
        val encoded = HEADER + nonce + cipher.doFinal(plain)
        val atomic = AtomicFile(segment(index))
        val out = atomic.startWrite()
        try { out.write(encoded); atomic.finishWrite(out) }
        catch (e: Exception) { atomic.failWrite(out); throw e }
    }

    private fun rotate() {
        val oldest = segment(segmentCount - 1)
        if (oldest.exists() && !oldest.delete()) throw IOException("Cannot rotate diagnostics")
        for (index in segmentCount - 2 downTo 0) {
            val source = segment(index)
            if (source.exists() && !source.renameTo(segment(index + 1))) throw IOException("Cannot rotate diagnostics")
        }
    }
    private fun serialize(records: List<RecordedDiagnostic>): ByteArray {
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use { out ->
            for (record in records) {
                out.writeLong(record.timestampMillis)
                out.writeUTF(record.event.type.name)
                out.writeUTF(record.event.reason?.name ?: "")
                out.writeInt(record.event.attempt ?: -1)
            }
        }
        return output.toByteArray()
    }
    private fun deserialize(bytes: ByteArray): List<RecordedDiagnostic> {
        val records = mutableListOf<RecordedDiagnostic>()
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            while (input.available() > 0) {
                val time = input.readLong()
                val type = DiagnosticType.valueOf(input.readUTF())
                val reason = input.readUTF().let { if (it.isEmpty()) null else DiagnosticReason.valueOf(it) }
                val attempt = input.readInt().let { if (it == -1) null else it }
                records.add(RecordedDiagnostic(time, DiagnosticEvent(type, reason, attempt)))
            }
        }
        return records
    }
    private suspend fun <T> guarded(code: String, action: suspend () -> T): AppResult<T> = withContext(Dispatchers.IO) {
        mutex.withLock {
            try { AppResult.Success(action()) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { AppResult.Failure(AppError.System(code, e)) }
        }
    }
    companion object {
        private val mutex = Mutex()
        private val SEGMENT_NAME = Regex("events\\.(\\d+)(?:\\.(?:bak|new))?")
        private val HEADER = byteArrayOf(0x44, 0x49, 0x41, 0x01)
        private const val NONCE_SIZE = 12
        private const val KEY_NAME = "diagnostic-log-key"
    }
}
