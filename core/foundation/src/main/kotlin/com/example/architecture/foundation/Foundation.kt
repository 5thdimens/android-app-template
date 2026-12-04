package com.example.architecture.foundation

sealed interface AppResult<out T> {
    data class Success<T>(val value: T) : AppResult<T>
    data class Failure(val error: AppError) : AppResult<Nothing>
}

sealed interface AppError {
    val code: String
    data class Business(override val code: String) : AppError
    data class Network(override val code: String, val retryable: Boolean) : AppError
    data class System(override val code: String, val cause: Throwable? = null) : AppError
}

/** Only predefined event types and bounded numeric metadata can enter diagnostics. */
enum class DiagnosticType { CONFIG_REFRESH_FAILED, SYNC_SCHEDULE_FAILED, SYNC_STORAGE_FAILED, JOB_DEAD_LETTER, SESSION_RECOVERY_FAILED }
enum class DiagnosticReason { NON_RETRYABLE, ATTEMPTS_EXHAUSTED }
data class DiagnosticEvent(val type: DiagnosticType, val reason: DiagnosticReason? = null, val attempt: Int? = null) {
    init { require(attempt == null || attempt in 0..5) }
}
data class RecordedDiagnostic(val timestampMillis: Long, val event: DiagnosticEvent)
fun interface Logger { fun log(event: DiagnosticEvent) }
interface Diagnostics : Logger { fun breadcrumbs(): List<RecordedDiagnostic> }
interface DiagnosticsOwner { val diagnostics: Diagnostics }
fun interface DiagnosticSink { fun emit(record: RecordedDiagnostic) }
fun interface CrashReporter { fun report(event: DiagnosticEvent) }
fun interface Clock { fun nowMillis(): Long }
