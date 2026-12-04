package com.example.architecture.data

import com.example.architecture.domain.SecretVaultPort
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import com.example.architecture.network.CredentialStore
import com.example.architecture.network.Credentials
import java.io.*
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Serializes all operations in this single-process app, including logout and refresh. */
class VaultCredentialStore(private val vault: SecretVaultPort, private val entryName: String = "auth-session") : CredentialStore {
    override suspend fun read(): AppResult<Credentials?> = guarded { readUnlocked() }
    override suspend fun set(value: Credentials): AppResult<Unit> = guarded {
        val previous = readUnlocked()
        require(!value.refreshPending && (previous == null || previous.session != value.session))
        writeUnlocked(value)
    }
    override suspend fun replaceIfCurrent(expected: Credentials, value: Credentials): AppResult<Boolean> = guarded {
        require(value.session == expected.session &&
            ((!expected.refreshPending && value.refreshPending && value.revision == expected.revision) ||
             (expected.refreshPending && !value.refreshPending && value.revision != expected.revision)))
        if (readUnlocked() != expected) false else { writeUnlocked(value); true }
    }
    override suspend fun replaceSessionIfCurrent(expected: Credentials, value: Credentials): AppResult<Boolean> = guarded {
        require(value.session != expected.session && !value.refreshPending)
        if (readUnlocked() != expected) false else { writeUnlocked(value); true }
    }
    override suspend fun clear(): AppResult<Unit> = guarded {
        if (vault.remove(entryName) !is AppResult.Success) throw IOException("Cannot clear credentials")
    }
    private suspend fun readUnlocked(): Credentials? {
        val bytes = when (val result = vault.read(entryName)) {
            is AppResult.Failure -> throw IOException("Cannot read credentials")
            is AppResult.Success -> result.value ?: return null
        }
        try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                if (input.readInt() != VERSION) throw IOException("Unsupported credentials format")
                val session = UUID(input.readLong(), input.readLong())
                val revision = UUID(input.readLong(), input.readLong())
                val access = input.readUTF()
                val refresh = input.readUTF()
                val pending = input.readBoolean()
                if (input.available() != 0) throw IOException("Invalid credentials format")
                return Credentials(session, revision, access, refresh, pending)
            }
        } finally { bytes.fill(0) }
    }
    private suspend fun writeUnlocked(value: Credentials) {
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use { out ->
            out.writeInt(VERSION)
            out.writeLong(value.session.mostSignificantBits); out.writeLong(value.session.leastSignificantBits)
            out.writeLong(value.revision.mostSignificantBits); out.writeLong(value.revision.leastSignificantBits)
            out.writeUTF(value.accessToken); out.writeUTF(value.refreshToken); out.writeBoolean(value.refreshPending)
        }
        val bytes = output.toByteArray()
        try { if (vault.write(entryName, bytes) !is AppResult.Success) throw IOException("Cannot store credentials") }
        finally { bytes.fill(0) }
    }
    private suspend fun <T> guarded(action: suspend () -> T): AppResult<T> = withContext(Dispatchers.IO) {
        mutex.withLock {
            try { AppResult.Success(action()) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { AppResult.Failure(AppError.System("CREDENTIAL_STORE_FAILED")) }
        }
    }
    companion object {
        private const val VERSION = 1
        private val mutex = Mutex()
    }
}
