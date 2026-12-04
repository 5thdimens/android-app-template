package com.example.architecture.telemetry

import com.example.architecture.foundation.Clock
import com.example.architecture.foundation.DiagnosticEvent
import com.example.architecture.foundation.DiagnosticSink
import com.example.architecture.foundation.Diagnostics
import com.example.architecture.foundation.RecordedDiagnostic
import java.util.ArrayDeque

/** Keeps only typed, non-user-supplied fields; arbitrary text never reaches a sink. */
class StructuredDiagnostics(
    private val clock: Clock,
    sinks: List<DiagnosticSink> = emptyList(),
    private val capacity: Int = 100,
) : Diagnostics {
    init { require(capacity > 0) }
    private val sinks = sinks.toList()
    private val buffer = ArrayDeque<RecordedDiagnostic>(capacity)
    private val lock = Any()

    override fun log(event: DiagnosticEvent) {
        val record = RecordedDiagnostic(clock.nowMillis(), event)
        synchronized(lock) {
            if (buffer.size == capacity) buffer.removeFirst()
            buffer.addLast(record)
        }
        for (sink in sinks) {
            try { sink.emit(record) } catch (_: RuntimeException) { /* Diagnostics must not break the app. */ }
        }
    }
    override fun breadcrumbs(): List<RecordedDiagnostic> = synchronized(lock) { buffer.toList() }
}
