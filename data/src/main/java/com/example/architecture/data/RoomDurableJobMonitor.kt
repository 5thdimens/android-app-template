package com.example.architecture.data

import android.content.Context
import com.example.architecture.domain.DurableJobMonitor
import com.example.architecture.domain.DurableJobSnapshot
import com.example.architecture.domain.DurableJobState
import com.example.architecture.session.SessionGate
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

@OptIn(ExperimentalCoroutinesApi::class)
class RoomDurableJobMonitor internal constructor(
    private val gate: SessionGate,
    private val dao: suspend () -> DurableJobDao,
) : DurableJobMonitor {
    constructor(context: Context, gate: SessionGate) : this(gate, { LocationDatabase.get(context.applicationContext).durableJobs() })

    override fun observeJobs() = gate.isOpen.flatMapLatest { open ->
        if (!open) flowOf(emptyList()) else flow {
            emitAll(dao().observeAll().map { rows -> rows.map { row ->
                DurableJobSnapshot(UUID.fromString(row.id), row.type, DurableJobState.valueOf(row.state), row.attempts,
                    row.maxAttempts, row.enqueuedAtMillis, row.notBeforeMillis, row.lastErrorCode)
            } })
        }
    }
}
