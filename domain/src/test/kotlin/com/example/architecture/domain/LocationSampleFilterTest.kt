package com.example.architecture.domain

import org.junit.Assert.*
import org.junit.Test

class LocationSampleFilterTest {
    private val first = LocationSample(51.5074, -0.1278, 1_000L)
    @Test fun acceptsPlausibleAccurateMovement() {
        assertTrue(LocationSampleFilter.accepts(null, first, 20f))
        assertTrue(LocationSampleFilter.accepts(first, LocationSample(51.5075, -0.1278, 11_000L), 20f))
    }
    @Test fun rejectsLowQualityDuplicateOutOfOrderAndImpossibleFixes() {
        assertFalse(LocationSampleFilter.accepts(null, first, null))
        assertFalse(LocationSampleFilter.accepts(null, first, 2001f))
        assertFalse(LocationSampleFilter.accepts(first, first.copy(recordedAtMillis = 2_000), 10f))
        assertFalse(LocationSampleFilter.accepts(first, first.copy(latitude = 51.6, recordedAtMillis = 999), 10f))
        assertFalse(LocationSampleFilter.accepts(first, first.copy(latitude = 52.0, recordedAtMillis = 2_000), 10f))
    }
}
