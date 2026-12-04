package com.example.architecture.security

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.foundation.AppResult
import java.io.File
import java.io.RandomAccessFile
import java.security.KeyStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidSecretVaultTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var vault: AndroidSecretVault
    private val entry get() = File(context.noBackupFilesDir, "secret-vault/refresh.vault")

    @Before fun setUp() = runBlocking { vault = AndroidSecretVault(context); assertTrue(vault.clear() is AppResult.Success) }
    @After fun tearDown() = runBlocking { assertTrue(vault.clear() is AppResult.Success) }

    @Test fun roundTripPersistsEncryptedAndRejectsInvalidNames() = runBlocking {
        val secret = "example-refresh-token".toByteArray()
        assertTrue(vault.write("refresh", secret) is AppResult.Success)
        assertFalse(entry.readBytes().toString(Charsets.ISO_8859_1).contains("example-refresh-token"))
        val reopened = AndroidSecretVault(context).read("refresh") as AppResult.Success
        assertArrayEquals(secret, reopened.value)
        assertTrue(vault.write("../escape", secret) is AppResult.Failure)
        assertTrue(vault.remove("refresh") is AppResult.Success)
        assertNull((vault.read("refresh") as AppResult.Success).value)
    }

    @Test fun tamperingAndMissingKeyFailClosed() = runBlocking {
        assertTrue(vault.write("refresh", "secret".toByteArray()) is AppResult.Success)
        RandomAccessFile(entry, "rw").use { file ->
            file.seek(file.length() - 1)
            val last = file.read()
            file.seek(file.length() - 1)
            file.write(last xor 1)
        }
        assertTrue(vault.read("refresh") is AppResult.Failure)
        val before = entry.readBytes()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("${context.packageName}.secret-vault.v1") }
        assertTrue(vault.read("refresh") is AppResult.Failure)
        assertTrue(vault.write("other", "value".toByteArray()) is AppResult.Failure)
        assertArrayEquals(before, entry.readBytes())
    }
    @Test fun incompleteWriteAndSwappedEntriesAreNotReportedAsMissingOrValid() = runBlocking {
        entry.parentFile?.mkdirs()
        val incomplete = File("${entry.path}.new")
        incomplete.writeBytes(byteArrayOf(1, 2, 3))
        assertTrue(vault.read("refresh") is AppResult.Failure)
        incomplete.delete()
        assertTrue(vault.write("refresh", "first".toByteArray()) is AppResult.Success)
        assertTrue(vault.write("other", "second".toByteArray()) is AppResult.Success)
        entry.copyTo(File(entry.parentFile, "other.vault"), overwrite = true)
        assertTrue(vault.read("other") is AppResult.Failure)
    }

    @Test fun inaccessibleVaultDirectoryIsNotReportedAsAnEmptyVault() = runBlocking {
        val directory = entry.parentFile!!
        if (directory.exists()) assertTrue(directory.delete())
        directory.writeText("not a directory")
        try { assertTrue(vault.read("refresh") is AppResult.Failure) }
        finally { assertTrue(directory.delete()) }
    }

}
