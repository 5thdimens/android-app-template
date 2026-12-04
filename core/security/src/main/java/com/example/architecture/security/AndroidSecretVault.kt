package com.example.architecture.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import com.example.architecture.domain.SecretVaultPort
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** AES-GCM envelopes in app-private, non-backed-up storage; key material remains in Android Keystore. */
class AndroidSecretVault(context: Context) : SecretVaultPort {
    private val directory = File(context.applicationContext.noBackupFilesDir, "secret-vault")
    private val alias = "${context.applicationContext.packageName}.secret-vault.v1"

    override suspend fun read(name: String): AppResult<ByteArray?> = guarded("VAULT_READ_FAILED") {
        val target = fileFor(name)
        val file = AtomicFile(target)
        val encoded = try {
            file.openRead().use { input ->
                val size = input.channel.size()
                if (size < HEADER_SIZE + TAG_SIZE || size > HEADER_SIZE + TAG_SIZE + MAX_SECRET_BYTES) throw IOException("Invalid vault envelope length")
                input.readBytes()
            }
        } catch (e: FileNotFoundException) {
            if (directory.exists()) {
                val entries = directory.listFiles() ?: throw IOException("Cannot inspect vault directory", e)
                val names = associatedFiles(target).map(File::getName).toSet()
                if (entries.any { it.name in names }) throw e
            }
            return@guarded null
        }
        if (encoded.size < HEADER_SIZE + TAG_SIZE || encoded[0] != VERSION) throw IOException("Invalid vault envelope")
        val nonce = encoded.copyOfRange(1, HEADER_SIZE)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
        cipher.doFinal(encoded, HEADER_SIZE, encoded.size - HEADER_SIZE)
    }

    override suspend fun write(name: String, value: ByteArray): AppResult<Unit> = guarded("VAULT_WRITE_FAILED") {
        require(value.size <= MAX_SECRET_BYTES) { "Secret is too large" }
        val target = fileFor(name)
        ensureDirectory()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
        val nonce = cipher.iv
        if (nonce.size != NONCE_SIZE) throw IOException("Unexpected vault nonce size")
        val encoded = byteArrayOf(VERSION) + nonce + cipher.doFinal(value)
        val atomic = AtomicFile(target)
        val stream = atomic.startWrite()
        try {
            stream.write(encoded)
            atomic.finishWrite(stream)
        } catch (e: Exception) {
            atomic.failWrite(stream)
            throw e
        }
        syncDirectory(directory)
        if (!atomic.openRead().use { it.readBytes().contentEquals(encoded) }) throw IOException("Vault write did not persist")
    }

    override suspend fun remove(name: String): AppResult<Unit> = guarded("VAULT_REMOVE_FAILED") {
        val target = fileFor(name)
        AtomicFile(target).delete()
        if (associatedFiles(target).any(File::exists)) throw IOException("Could not remove vault entry")
        if (directory.isDirectory) syncDirectory(directory)
    }

    override suspend fun clear(): AppResult<Unit> = guarded("VAULT_CLEAR_FAILED") {
        if (directory.exists()) {
            val files = directory.listFiles() ?: throw IOException("Cannot inspect vault directory")
            for (file in files.filter { it.name.endsWith(SUFFIX) || it.name.endsWith("$SUFFIX.bak") || it.name.endsWith("$SUFFIX.new") }) {
                if (file.exists() && !file.delete()) throw IOException("Could not remove vault entry")
            }
            syncDirectory(directory)
        }
        keyStore().deleteEntry(alias)
    }

    private fun fileFor(name: String): File {
        require(NAME.matches(name)) { "Invalid vault entry name" }
        return File(directory, "$name$SUFFIX")
    }

    private fun key(create: Boolean): SecretKey {
        val store = keyStore()
        val existing = store.getKey(alias, null)
        if (existing != null) return existing as? SecretKey ?: throw IOException("Unexpected vault key type")
        if (!create) throw IOException("Vault key is unavailable")
        val files = directory.listFiles() ?: throw IOException("Cannot inspect vault directory")
        if (files.any { it.name.endsWith(SUFFIX) || it.name.endsWith("$SUFFIX.bak") || it.name.endsWith("$SUFFIX.new") }) {
            throw IOException("Vault key is unavailable for existing entries")
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
        }.generateKey()
    }

    private fun ensureDirectory() {
        if (!directory.isDirectory) {
            if (!directory.mkdirs()) throw IOException("Cannot create vault directory")
            syncDirectory(directory.parentFile ?: throw IOException("Missing vault parent directory"))
        }
    }

    private fun syncDirectory(path: File) {
        val fd = Os.open(path.absolutePath, OsConstants.O_RDONLY, 0)
        try { Os.fsync(fd) } finally { Os.close(fd) }
    }

    private fun keyStore() = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    private fun associatedFiles(base: File) = listOf(base, File("${base.path}.bak"), File("${base.path}.new"))
    private suspend fun <T> guarded(code: String, action: () -> T): AppResult<T> = withContext(Dispatchers.IO) {
        mutex.withLock {
            try { AppResult.Success(action()) }
            catch (e: Exception) { AppResult.Failure(AppError.System(code, e)) }
        }
    }

    companion object {
        private val mutex = Mutex()
        private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val SUFFIX = ".vault"
        private const val NONCE_SIZE = 12
        private const val HEADER_SIZE = 1 + NONCE_SIZE
        private const val TAG_SIZE = 16
        private const val TAG_BITS = 128
        private const val MAX_SECRET_BYTES = 65_536
        private const val VERSION: Byte = 1
    }
}
