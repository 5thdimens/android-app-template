package com.example.architecture.domain

import com.example.architecture.foundation.AppResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest

/**
 * Repairs a failed database-to-scheduler handoff while jobs stay enabled: after the
 * immediate reconciliation on activation, active rows are reconciled again every
 * [intervalMillis] until the flow deactivates or the caller's scope is cancelled.
 */
class DurableJobRepair(private val scheduler: DurableJobScheduler, private val intervalMillis: Long = 60_000L) {
    init { require(intervalMillis > 0) { "Repair interval must be positive" } }

    /** Failures are reported once per episode, not on every repeated attempt. */
    suspend fun run(enabled: Flow<Boolean>, onFailure: suspend () -> Unit) {
        enabled.collectLatest { active ->
            if (!active) return@collectLatest
            var previousFailed = false
            while (true) {
                val failed = scheduler.reconcile() is AppResult.Failure
                if (failed && !previousFailed) onFailure()
                previousFailed = failed
                delay(intervalMillis)
            }
        }
    }
}
