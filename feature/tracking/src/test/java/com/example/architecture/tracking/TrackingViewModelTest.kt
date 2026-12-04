package com.example.architecture.tracking

import com.example.architecture.domain.*
import com.example.architecture.foundation.AppResult
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TrackingViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun showsDataAfterOpeningStore() = runTest(dispatcher) {
        val sample = LocationSample(51.5, -0.1, 10)
        val job = JobSnapshot("job", JobState.QUEUED, 0)
        val viewModel = viewModel(flowOf(listOf(sample)), flowOf(listOf(job)))
        assertTrue(viewModel.state.value.loading)
        val collector = backgroundScope.launch { viewModel.state.collect() }
        advanceUntilIdle()
        assertFalse(viewModel.state.value.loading)
        assertFalse(viewModel.state.value.storageError)
        assertEquals(listOf(sample), viewModel.state.value.samples)
        assertEquals(listOf(job), viewModel.state.value.jobs)
        collector.cancel()
    }

    @Test fun storageFailureIsVisibleInsteadOfAnEmptySuccess() = runTest(dispatcher) {
        val viewModel = viewModel(flow { throw IOException("storage unavailable") }, flowOf(emptyList()))
        val collector = backgroundScope.launch { viewModel.state.collect() }
        advanceUntilIdle()
        assertFalse(viewModel.state.value.loading)
        assertTrue(viewModel.state.value.storageError)
        collector.cancel()
    }

    @Test fun exposesLiveTrackingKillSwitch() = runTest(dispatcher) {
        val flags = MutableStateFlow(OperationalFlags())
        val viewModel = viewModel(flowOf(emptyList()), flowOf(emptyList()), flags)
        val collector = backgroundScope.launch { viewModel.state.collect() }
        advanceUntilIdle()
        assertTrue(viewModel.state.value.trackingEnabled)
        flags.value = OperationalFlags(trackingEnabled = false)
        advanceUntilIdle()
        assertFalse(viewModel.state.value.trackingEnabled)
        collector.cancel()
    }

    @Test fun unavailableSessionHidesRecordsAndRestoresThemAfterReopen() = runTest(dispatcher) {
        val available = MutableStateFlow(true)
        val sample = LocationSample(1.0, 2.0, 3)
        val model = viewModel(flowOf(listOf(sample)), flowOf(emptyList()), sessionState = available)
        val collector = backgroundScope.launch { model.state.collect() }
        advanceUntilIdle()
        assertEquals(listOf(sample), model.state.value.samples)
        available.value = false
        advanceUntilIdle()
        assertFalse(model.state.value.sessionAvailable)
        assertTrue(model.state.value.samples.isEmpty())
        available.value = true
        advanceUntilIdle()
        assertTrue(model.state.value.sessionAvailable)
        assertEquals(listOf(sample), model.state.value.samples)
        collector.cancel()
    }

    @Test fun sessionClosureClearsOldFeedback() = runTest(dispatcher) {
        val available = MutableStateFlow(true)
        val generation = MutableStateFlow(1L)
        val model = viewModel(flowOf(emptyList()), flowOf(emptyList()), sessionState = available, sessionGeneration = generation)
        val collector = backgroundScope.launch { model.state.collect() }
        advanceUntilIdle()
        model.showMessage("Location saved on this device.")
        advanceUntilIdle()
        assertEquals("Location saved on this device.", model.state.value.message)
        available.value = false
        advanceUntilIdle()
        generation.value++
        available.value = true
        advanceUntilIdle()
        assertEquals(null, model.state.value.message)
        collector.cancel()
    }

    private fun viewModel(samples: Flow<List<LocationSample>>, jobs: Flow<List<JobSnapshot>>, configFlags: MutableStateFlow<OperationalFlags> = MutableStateFlow(OperationalFlags()), sessionState: MutableStateFlow<Boolean> = MutableStateFlow(true), sessionGeneration: MutableStateFlow<Long> = MutableStateFlow(1L)) = TrackingViewModel(
        object : LocationRepository {
            override fun observeSamples() = samples
            override suspend fun record(sample: LocationSample): AppResult<Unit> = AppResult.Success(Unit)
        },
        object : JobMonitor { override fun observeJobs() = jobs },
        object : LocationTrackerPort {
            override val status: Flow<TrackingStatus> = flowOf(TrackingStatus.Stopped)
            override fun start(mode: TrackingMode): AppResult<Unit> = AppResult.Success(Unit)
            override fun stop() = Unit
        },
        object : OperationalConfigPort {
            override val flags = configFlags
            override suspend fun refresh(): AppResult<Unit> = AppResult.Success(Unit)
        },
        object : SessionAvailability { override val available = sessionState; override val generation = sessionGeneration },
    )
}
