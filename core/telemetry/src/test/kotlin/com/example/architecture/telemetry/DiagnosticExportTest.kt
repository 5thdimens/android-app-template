package com.example.architecture.telemetry

import com.example.architecture.foundation.*
import org.junit.Assert.assertEquals
import org.junit.Test

class DiagnosticExportTest {
    @Test fun writesOnlyTypedFieldsInOrder() {
        val records = listOf(
            RecordedDiagnostic(123, DiagnosticEvent(DiagnosticType.CONFIG_REFRESH_FAILED)),
            RecordedDiagnostic(456, DiagnosticEvent(DiagnosticType.JOB_DEAD_LETTER, DiagnosticReason.ATTEMPTS_EXHAUSTED, 5)),
        )
        assertEquals("timestamp_ms\ttype\treason\tattempt\n123\tCONFIG_REFRESH_FAILED\t\t\n456\tJOB_DEAD_LETTER\tATTEMPTS_EXHAUSTED\t5\n", DiagnosticExport.format(records))
    }
    @Test fun emptyExportContainsOnlyHeader() {
        assertEquals("timestamp_ms\ttype\treason\tattempt\n", DiagnosticExport.format(emptyList()))
    }
}
