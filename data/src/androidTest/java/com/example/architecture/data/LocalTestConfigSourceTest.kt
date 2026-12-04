package com.example.architecture.data

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.architecture.config.OperationalConfigStore
import com.example.architecture.domain.OperationalFlags
import com.example.architecture.foundation.AppResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalTestConfigSourceTest {
    @Test fun fetchesAndPersistsSwitchesFromLocalService() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("configServer") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("operational_config", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            val store = OperationalConfigStore.get(context, LocalTestConfigSource())
            assertTrue(store.refresh() is AppResult.Success)
            assertEquals(OperationalFlags(trackingEnabled = false, jobsEnabled = true), store.flags.value)
            assertFalse(prefs.getBoolean("tracking_enabled", true))
            assertTrue(prefs.getBoolean("jobs_enabled", false))
        } finally { prefs.edit().clear().commit() }
    }
}
