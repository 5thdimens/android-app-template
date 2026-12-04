package com.example.architecture.domain

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class DurableJobsTest {
    @Test fun validatesTypesPayloadAndRetryPolicy() {
        assertThrows(IllegalArgumentException::class.java) { JobDefinition(UUID.randomUUID(), "invalid", byteArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) { JobDefinition(UUID.randomUUID(), "SYNC", ByteArray(10 * 1024 + 1)) }
        assertThrows(IllegalArgumentException::class.java) { JobDefinition(UUID.randomUUID(), "SYNC", byteArrayOf(), uniqueName = "../bad") }
        assertThrows(IllegalArgumentException::class.java) { JobRetryPolicy(initialDelayMillis = 9_999) }
        assertThrows(IllegalArgumentException::class.java) { JobRetryPolicy(maxAttempts = 0) }
        assertEquals(0, JobRetryPolicy(JobRetryStrategy.NONE, 0, 1).initialDelayMillis)
    }
    @Test fun payloadIsDefensivelyCopiedInBothDirections() {
        val source = byteArrayOf(1, 2)
        val definition = JobDefinition(UUID.randomUUID(), "SYNC", source)
        source[0] = 9
        val read = definition.payload()
        assertArrayEquals(byteArrayOf(1, 2), read)
        read[1] = 9
        assertArrayEquals(byteArrayOf(1, 2), definition.payload())
    }
}
