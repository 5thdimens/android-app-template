package com.example.architecture.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.foundation.AppResult
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidCleanupMarkerTest {
    private val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir, "marker-test-${UUID.randomUUID()}")
    @After fun cleanup() { directory.deleteRecursively() }

    @Test fun markerSurvivesRecreationAndFinishIsIdempotent() = runBlocking {
        val first = AndroidCleanupMarker(directory)
        assertEquals(false, (first.pending() as AppResult.Success).value)
        assertTrue(first.begin() is AppResult.Success)
        assertTrue(first.begin() is AppResult.Success)
        val reopened = AndroidCleanupMarker(directory)
        assertEquals(true, (reopened.pending() as AppResult.Success).value)
        assertTrue(reopened.finish() is AppResult.Success)
        assertTrue(reopened.finish() is AppResult.Success)
        assertEquals(false, (AndroidCleanupMarker(directory).pending() as AppResult.Success).value)
    }

    @Test fun orphanedOrCorruptMarkerCannotBeTreatedAsClean() = runBlocking {
        directory.mkdirs()
        val unfinished = File(directory, "session-cleanup.marker.new")
        unfinished.writeBytes(byteArrayOf(1, 2, 3))
        val marker = AndroidCleanupMarker(directory)
        assertTrue(marker.pending() is AppResult.Failure)
        assertTrue(marker.begin() is AppResult.Failure)
        assertTrue(unfinished.exists())
        assertTrue(unfinished.delete())
        val file = File(directory, "session-cleanup.marker")
        file.writeBytes(byteArrayOf(0, 0, 0, 0))
        assertTrue(marker.pending() is AppResult.Failure)
        assertTrue(marker.finish() is AppResult.Failure)
        assertArrayEquals(byteArrayOf(0, 0, 0, 0), file.readBytes())
    }
}
