package com.example.architecture.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.foundation.AppResult
import java.io.File
import java.util.UUID
import java.nio.file.Files
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BoundedFileCacheTest {
    private val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "test-${UUID.randomUUID()}")
    @After fun clean() { directory.deleteRecursively() }
    private fun bytes(text: String) = text.toByteArray()
    private fun value(result: AppResult<ByteArray?>): String? = (result as AppResult.Success).value?.toString(Charsets.UTF_8)

    @Test fun evictsLeastRecentlyUsedAndRetainsStateAcrossInstances() = runBlocking {
        val cache = BoundedFileCache(directory, 6, 3)
        assertTrue(cache.put("first", bytes("aa")) is AppResult.Success)
        cache.put("second", bytes("bb")); cache.put("third", bytes("cc"))
        assertEquals("aa", value(cache.get("first")))
        cache.put("fourth", bytes("dd"))
        val reopened = BoundedFileCache(directory, 6, 3)
        assertNull(value(reopened.get("second")))
        assertEquals("aa", value(reopened.get("first")))
        assertEquals("cc", value(reopened.get("third")))
        assertEquals("dd", value(reopened.get("fourth")))
        assertTrue(directory.listFiles()!!.sumOf { it.length() } <= 6)
    }

    @Test fun rejectsOversizedValuesAndBoundsEmptyEntries() = runBlocking {
        val cache = BoundedFileCache(directory, 2, 2)
        assertTrue(cache.put("too-large", bytes("abc")) is AppResult.Failure)
        cache.put("one", byteArrayOf()); cache.put("two", byteArrayOf()); cache.put("three", byteArrayOf())
        assertNull(value(cache.get("one")))
        assertEquals(2, directory.listFiles()!!.size)
        assertTrue(cache.clear() is AppResult.Success)
        assertEquals(0, directory.listFiles()!!.size)
    }

    @Test fun hashesKeysAndDiscardsInterruptedTemporaryWrites() = runBlocking {
        val cache = BoundedFileCache(directory, 10, 10)
        assertTrue(cache.put("../../outside", bytes("ok")) is AppResult.Success)
        assertEquals("ok", value(cache.get("../../outside")))
        val target = directory.listFiles()!!.single()
        assertTrue(target.name.matches(Regex("[a-f0-9]{64}\\.cache")))
        val unfinished = File(directory, "${target.name}.new")
        unfinished.writeBytes(bytes("partial"))
        assertEquals("ok", value(cache.get("../../outside")))
        assertFalse(unfinished.exists())
    }

    @Test fun concurrentWritesStayWithinBothLimits() = runBlocking {
        val cache = BoundedFileCache(directory, 12, 3)
        coroutineScope {
            (0 until 20).map { index -> async { cache.put("key-$index", bytes("1234")) } }
                .awaitAll().forEach { assertTrue(it is AppResult.Success) }
        }
        val files = directory.listFiles()!!
        assertTrue(files.size <= 3)
        assertTrue(files.sumOf { it.length() } <= 12)
    }

    @Test fun rejectsSymlinkEntriesWithoutTouchingTarget() = runBlocking {
        val cache = BoundedFileCache(directory, 10, 10)
        cache.put("entry", bytes("ok"))
        val entry = directory.listFiles()!!.single()
        val outside = File(directory.parentFile, "outside-${UUID.randomUUID()}")
        outside.writeText("safe")
        try {
            assertTrue(entry.delete())
            Files.createSymbolicLink(entry.toPath(), outside.toPath())
            assertTrue(cache.get("entry") is AppResult.Failure)
            assertEquals("safe", outside.readText())
        } finally { Files.deleteIfExists(entry.toPath()); outside.delete() }
    }

    @Test fun reopeningWithLowerLimitsEvictsOldEntries() = runBlocking {
        val cache = BoundedFileCache(directory, 10, 10)
        cache.put("old", bytes("1234")); cache.put("new", bytes("5678"))
        val smaller = BoundedFileCache(directory, 4, 1)
        assertEquals("5678", value(smaller.get("new")))
        assertNull(value(smaller.get("old")))
    }
}
