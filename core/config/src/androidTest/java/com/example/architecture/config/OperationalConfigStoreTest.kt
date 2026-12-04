package com.example.architecture.config

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.domain.OperationalFlags
import com.example.architecture.domain.RemoteConfigSource
import com.example.architecture.foundation.AppResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OperationalConfigStoreTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    @Before fun clearBefore() { context.getSharedPreferences("operational_config", Context.MODE_PRIVATE).edit().clear().commit() }
    @After fun clearAfter() { context.getSharedPreferences("operational_config", Context.MODE_PRIVATE).edit().clear().commit() }

    @Test fun remoteFlagsPersistAndFailureKeepsLastKnownSettings() = runBlocking {
        var reply: OperationalFlags? = OperationalFlags(false, false)
        var failing = false
        val remote = RemoteConfigSource { if (failing) error("unavailable") else reply }
        val store = OperationalConfigStore(context, remote)
        assertEquals(OperationalFlags(), store.flags.value)
        assertTrue(store.refresh() is AppResult.Success)
        assertEquals(OperationalFlags(false, false), store.flags.value)
        val reopened = OperationalConfigStore(context, RemoteConfigSource { null })
        assertEquals(OperationalFlags(false, false), reopened.flags.value)
        failing = true
        assertTrue(store.refresh() is AppResult.Failure)
        assertEquals(OperationalFlags(false, false), store.flags.value)
        failing = false
        reply = OperationalFlags(true, true)
        assertTrue(store.refresh() is AppResult.Success)
        assertEquals(OperationalFlags(), store.flags.value)
    }
}
