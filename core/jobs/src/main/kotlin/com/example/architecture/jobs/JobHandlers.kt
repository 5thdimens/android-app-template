package com.example.architecture.jobs

import com.example.architecture.foundation.AppError

/** Execution result only; each persistent job store owns attempts and dead-letter state. */
sealed interface JobOutcome {
    data object Complete : JobOutcome
    data object Retry : JobOutcome
    data class Failed(val error: AppError) : JobOutcome
}

/** Payloads are serialized by the caller; implementations must not retain or log secrets. */
fun interface JobHandler { suspend fun execute(payload: ByteArray): JobOutcome }
data class JobHandlerRegistration(val type: String, val handler: JobHandler)

/** Immutable dispatch table. Unknown types and oversized payloads fail without running a handler. */
class JobHandlerRegistry(registrations: List<JobHandlerRegistration>) {
    private val handlers: Map<String, JobHandler>
    init {
        require(registrations.all { TYPE.matches(it.type) }) { "Invalid job type" }
        handlers = registrations.associate { it.type to it.handler }
        require(handlers.size == registrations.size) { "Duplicate job type" }
    }
    suspend fun execute(type: String, payload: ByteArray = byteArrayOf()): JobOutcome {
        if (!TYPE.matches(type)) return JobOutcome.Failed(AppError.Business("INVALID_JOB_TYPE"))
        if (payload.size > MAX_PAYLOAD_BYTES) return JobOutcome.Failed(AppError.Business("JOB_PAYLOAD_TOO_LARGE"))
        val handler = handlers[type] ?: return JobOutcome.Failed(AppError.Business("UNKNOWN_JOB_TYPE"))
        return handler.execute(payload.copyOf())
    }
    companion object {
        const val MAX_PAYLOAD_BYTES = 10 * 1024
        private val TYPE = Regex("[A-Z][A-Z0-9_]{0,63}")
    }
}
