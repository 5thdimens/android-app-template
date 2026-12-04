package com.example.architecture.data

import com.example.architecture.foundation.*
import java.io.Closeable
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** Non-blocking producer with a bounded queue; flush reports writes or queue overflow. */
class AsyncDiagnosticSink(private val journal: EncryptedDiagnosticJournal, capacity: Int = 256) : DiagnosticSink, Closeable {
    init { require(capacity > 0) }
    private sealed interface Command {
        data class Write(val record: RecordedDiagnostic) : Command
        data class Barrier(val result: CompletableDeferred<AppResult<Unit>>) : Command
    }
    private val queue = Channel<Command>(capacity)
    private val dropped = AtomicLong()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val worker = scope.launch {
        var failure: AppError? = null
        for (command in queue) when (command) {
            is Command.Write -> when (val result = journal.append(command.record)) {
                is AppResult.Failure -> failure = result.error
                is AppResult.Success -> Unit
            }
            is Command.Barrier -> {
                val lost = dropped.getAndSet(0)
                command.result.complete(when {
                    failure != null -> AppResult.Failure(failure)
                    lost > 0 -> AppResult.Failure(AppError.System("DIAGNOSTIC_QUEUE_OVERFLOW"))
                    else -> AppResult.Success(Unit)
                })
                failure = null
            }
        }
    }

    override fun emit(record: RecordedDiagnostic) {
        if (queue.trySend(Command.Write(record)).isFailure) dropped.incrementAndGet()
    }
    suspend fun flush(): AppResult<Unit> {
        val result = CompletableDeferred<AppResult<Unit>>()
        return try { queue.send(Command.Barrier(result)); result.await() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { AppResult.Failure(AppError.System("DIAGNOSTIC_FLUSH_FAILED", e)) }
    }
    override fun close() { queue.close() }
    suspend fun awaitClosed() { worker.join() }
}
