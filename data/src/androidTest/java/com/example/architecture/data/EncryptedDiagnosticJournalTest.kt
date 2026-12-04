package com.example.architecture.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.domain.SecretVaultPort
import com.example.architecture.foundation.*
import com.example.architecture.security.AndroidSecretVault
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EncryptedDiagnosticJournalTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory = File(context.noBackupFilesDir, "test-diagnostics-${UUID.randomUUID()}")
    @After fun cleanup() { directory.deleteRecursively() }
    private fun record(index: Int) = RecordedDiagnostic(index.toLong(), DiagnosticEvent(DiagnosticType.JOB_DEAD_LETTER, DiagnosticReason.NON_RETRYABLE, 1))
    private fun records(result: AppResult<List<RecordedDiagnostic>>) = (result as AppResult.Success).value

    @Test fun rotatesEncryptedSegmentsAndReopensInOrder() = runBlocking {
        val vault = MemoryVault()
        val journal = EncryptedDiagnosticJournal(directory, vault, 128, 2)
        repeat(12) { assertTrue(journal.append(record(it)) is AppResult.Success) }
        val files = directory.listFiles()!!
        assertEquals(2, files.size)
        assertTrue(files.all { it.length() <= 128 + 32 })
        assertTrue(files.none { String(it.readBytes(), Charsets.ISO_8859_1).contains("JOB_DEAD_LETTER") })
        val restored = records(EncryptedDiagnosticJournal(directory, vault, 128, 2).readAll())
        assertTrue(restored.size in 1 until 12)
        assertEquals(11L, restored.last().timestampMillis)
        assertEquals(restored.sortedBy { it.timestampMillis }, restored)
    }

    @Test fun missingOrWrongKeyDoesNotReplaceExistingFiles() = runBlocking {
        val vault = MemoryVault()
        val journal = EncryptedDiagnosticJournal(directory, vault)
        assertTrue(journal.append(record(1)) is AppResult.Success)
        val original = File(directory, "events.0").readBytes()
        val saved = vault.value!!.copyOf()
        vault.value = null
        assertTrue(journal.append(record(2)) is AppResult.Failure)
        assertArrayEquals(original, File(directory, "events.0").readBytes())
        vault.value = ByteArray(32) { 9 }
        assertTrue(journal.append(record(2)) is AppResult.Failure)
        assertArrayEquals(original, File(directory, "events.0").readBytes())
        vault.value = saved
        assertEquals(listOf(record(1)), records(journal.readAll()))
    }

    @Test fun tamperFailsClosedAndInterruptedAtomicWriteRetainsPreviousSegment() = runBlocking {
        val vault = MemoryVault()
        val journal = EncryptedDiagnosticJournal(directory, vault)
        assertTrue(journal.append(record(1)) is AppResult.Success)
        val file = File(directory, "events.0")
        val valid = file.readBytes()
        File(directory, "events.0.new").writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(listOf(record(1)), records(journal.readAll()))
        assertArrayEquals(valid, file.readBytes())
        val tampered = valid.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        file.writeBytes(tampered)
        assertTrue(journal.append(record(2)) is AppResult.Failure)
        assertArrayEquals(tampered, file.readBytes())
    }

    @Test fun narrowerConfigurationDoesNotDiscardUnrecognizedSegments() = runBlocking {
        val vault = MemoryVault()
        val journal = EncryptedDiagnosticJournal(directory, vault, 128, 3)
        repeat(8) { assertTrue(journal.append(record(it)) is AppResult.Success) }
        val oldest = File(directory, "events.2")
        assertTrue(oldest.exists())
        val original = oldest.readBytes()
        vault.value = null
        val narrower = EncryptedDiagnosticJournal(directory, vault, 128, 2)
        assertTrue(narrower.append(record(9)) is AppResult.Failure)
        assertArrayEquals(original, oldest.readBytes())
    }

    @Test fun keySurvivesRealVaultRecreation() = runBlocking {
        val vault = AndroidSecretVault(context)
        assertTrue(vault.remove("diagnostic-log-key") is AppResult.Success)
        try {
            assertTrue(EncryptedDiagnosticJournal(directory, vault).append(record(7)) is AppResult.Success)
            val reopened = EncryptedDiagnosticJournal(directory, AndroidSecretVault(context))
            assertEquals(listOf(record(7)), records(reopened.readAll()))
        } finally { vault.remove("diagnostic-log-key") }
    }

    @Test fun asynchronousSinkFlushesAndReportsWriteFailure() = runBlocking {
        val vault = MemoryVault()
        val journal = EncryptedDiagnosticJournal(directory, vault)
        val sink = AsyncDiagnosticSink(journal)
        try {
            sink.emit(record(1)); sink.emit(record(2))
            assertTrue(sink.flush() is AppResult.Success)
            assertEquals(listOf(record(1), record(2)), records(journal.readAll()))
            vault.value = null
            sink.emit(record(3))
            assertTrue(sink.flush() is AppResult.Failure)
        } finally { sink.close(); sink.awaitClosed() }
    }

    @Test fun boundedQueueReportsOverflow() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val vault = MemoryVault(gate, entered)
        val sink = AsyncDiagnosticSink(EncryptedDiagnosticJournal(directory, vault), capacity = 1)
        try {
            sink.emit(record(1))
            entered.await()
            sink.emit(record(2)); sink.emit(record(3))
            gate.complete(Unit)
            val result = sink.flush()
            assertTrue(result is AppResult.Failure)
            assertEquals("DIAGNOSTIC_QUEUE_OVERFLOW", (result as AppResult.Failure).error.code)
        } finally { gate.complete(Unit); sink.close(); sink.awaitClosed() }
    }

    private class MemoryVault(private val gate: CompletableDeferred<Unit>? = null, private val entered: CompletableDeferred<Unit>? = null) : SecretVaultPort {
        var value: ByteArray? = null
        override suspend fun read(name: String): AppResult<ByteArray?> { entered?.complete(Unit); gate?.await(); return AppResult.Success(value?.copyOf()) }
        override suspend fun write(name: String, value: ByteArray): AppResult<Unit> { this.value = value.copyOf(); return AppResult.Success(Unit) }
        override suspend fun remove(name: String): AppResult<Unit> { value = null; return AppResult.Success(Unit) }
        override suspend fun clear(): AppResult<Unit> { value = null; return AppResult.Success(Unit) }
    }
}
