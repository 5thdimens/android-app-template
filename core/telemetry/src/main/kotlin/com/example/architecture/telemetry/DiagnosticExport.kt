package com.example.architecture.telemetry

import com.example.architecture.foundation.RecordedDiagnostic

/** Only the typed, non-user-supplied event fields can be exported. */
object DiagnosticExport {
    fun format(records: List<RecordedDiagnostic>): String = buildString {
        append("timestamp_ms\ttype\treason\tattempt\n")
        for (record in records) {
            append(record.timestampMillis).append('\t')
            append(record.event.type.name).append('\t')
            append(record.event.reason?.name.orEmpty()).append('\t')
            record.event.attempt?.let { append(it) }
            append('\n')
        }
    }
}
