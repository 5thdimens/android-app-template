package com.example.architecture

import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.foundation.DiagnosticEvent
import com.example.architecture.foundation.DiagnosticType
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import com.example.architecture.domain.*
import com.example.architecture.data.AsyncDiagnosticSink
import com.example.architecture.data.EncryptedDiagnosticJournal
import com.example.architecture.foundation.Diagnostics
import java.io.File
import dagger.hilt.android.EntryPointAccessors
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiagnosticExportFixtureTest {
    @Test fun writesTypedDiagnosticsToChosenContentUri() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName == "com.example.architecture.fixture")
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, DebugToolsDependencies::class.java)
        deps.diagnostics().log(DiagnosticEvent(DiagnosticType.CONFIG_REFRESH_FAILED))
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "fixture-${UUID.randomUUID()}.tsv")
            put(MediaStore.MediaColumns.MIME_TYPE, "text/tab-separated-values")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download")
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
        try {
            assertTrue(exportDiagnostics(context, uri, deps))
            val exported = resolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
            assertTrue(exported.startsWith("timestamp_ms\ttype\treason\tattempt\n"))
            assertTrue(exported.contains("CONFIG_REFRESH_FAILED"))
            assertFalse(exported.contains("51.5074"))
            assertFalse(exported.contains("auth-session"))
            assertTrue(exported.lineSequence().drop(1).filter { it.isNotEmpty() }.all { it.split('\t').size == 4 })
        } finally { resolver.delete(uri, null, null) }
    }
    @Test fun failedFlushDoesNotOverwriteChosenDocument() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName == "com.example.architecture.fixture")
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val vault = object : SecretVaultPort {
            override suspend fun read(name: String): AppResult<ByteArray?> = AppResult.Failure(AppError.System("UNAVAILABLE"))
            override suspend fun write(name: String, value: ByteArray): AppResult<Unit> = AppResult.Failure(AppError.System("UNAVAILABLE"))
            override suspend fun remove(name: String): AppResult<Unit> = AppResult.Failure(AppError.System("UNAVAILABLE"))
            override suspend fun clear(): AppResult<Unit> = AppResult.Failure(AppError.System("UNAVAILABLE"))
        }
        val directory = File(context.cacheDir, "diagnostic-fixture-${UUID.randomUUID()}")
        val journal = EncryptedDiagnosticJournal(directory, vault)
        val sink = AsyncDiagnosticSink(journal)
        val deps = object : DebugToolsDependencies {
            override fun durableJobs(): com.example.architecture.domain.DurableJobMonitor = error("unused")
            override fun jobs(): JobMonitor = error("unused")
            override fun scheduler(): JobScheduler = error("unused")
            override fun repository(): LocationRepository = error("unused")
            override fun config(): OperationalConfigPort = error("unused")
            override fun journal() = journal
            override fun sink() = sink
            override fun diagnostics(): Diagnostics = error("unused")
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "fixture-${UUID.randomUUID()}.tsv")
            put(MediaStore.MediaColumns.MIME_TYPE, "text/tab-separated-values")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download")
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
        try {
            resolver.openOutputStream(uri, "wt")!!.bufferedWriter().use { it.write("sentinel") }
            sink.emit(com.example.architecture.foundation.RecordedDiagnostic(1, DiagnosticEvent(DiagnosticType.CONFIG_REFRESH_FAILED)))
            assertFalse(exportDiagnostics(context, uri, deps))
            assertEquals("sentinel", resolver.openInputStream(uri)!!.bufferedReader().use { it.readText() })
        } finally {
            sink.close(); sink.awaitClosed()
            resolver.delete(uri, null, null)
            directory.deleteRecursively()
        }
    }

}
