package com.example.architecture.telemetry

import com.example.architecture.foundation.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class StructuredDiagnosticsTest {
    @Test fun keepsNewestHundredAndReturnsIndependentSnapshots() {
        var time = 0L
        val diagnostics = StructuredDiagnostics(Clock { ++time })
        repeat(105) { diagnostics.log(DiagnosticEvent(DiagnosticType.CONFIG_REFRESH_FAILED)) }
        val snapshot = diagnostics.breadcrumbs()
        assertEquals(100, snapshot.size)
        assertEquals(6L, snapshot.first().timestampMillis)
        diagnostics.log(DiagnosticEvent(DiagnosticType.SYNC_STORAGE_FAILED))
        assertEquals(6L, snapshot.first().timestampMillis)
        assertEquals(7L, diagnostics.breadcrumbs().first().timestampMillis)
    }

    @Test fun sinkFailureDoesNotPreventOtherSinksOrBreadcrumbs() {
        val received = mutableListOf<RecordedDiagnostic>()
        val diagnostics = StructuredDiagnostics(Clock { 42 }, listOf(DiagnosticSink { error("sink failed") }, DiagnosticSink { received.add(it) }))
        diagnostics.log(DiagnosticEvent(DiagnosticType.JOB_DEAD_LETTER, DiagnosticReason.NON_RETRYABLE, 1))
        assertEquals(1, received.size)
        assertEquals(received, diagnostics.breadcrumbs())
    }

    @Test fun concurrentEventsRemainBounded() {
        val diagnostics = StructuredDiagnostics(Clock { 1 }, capacity = 100)
        val executor = Executors.newFixedThreadPool(4)
        try {
            repeat(400) { executor.submit { diagnostics.log(DiagnosticEvent(DiagnosticType.SYNC_STORAGE_FAILED)) } }
            executor.shutdown()
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))
            assertEquals(100, diagnostics.breadcrumbs().size)
        } finally { executor.shutdownNow() }
    }

    @Test fun eventMetadataCannotContainUnboundedUserInput() {
        assertThrows(IllegalArgumentException::class.java) { DiagnosticEvent(DiagnosticType.JOB_DEAD_LETTER, attempt = 123456) }
        assertEquals(setOf("type", "reason", "attempt"), DiagnosticEvent::class.java.declaredFields.filterNot { it.isSynthetic }.map { it.name }.toSet())
    }
}
