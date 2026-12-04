package com.example.architecture.domain

import kotlin.math.*

/** Rejects unusable fixes, duplicate points, out-of-order fixes and implausible jumps. */
object LocationSampleFilter {
    fun accepts(previous: LocationSample?, sample: LocationSample, accuracyMeters: Float?): Boolean {
        if (accuracyMeters == null || !accuracyMeters.isFinite() || accuracyMeters < 0f || accuracyMeters > 2000f) return false
        if (previous == null) return true
        if (sample.recordedAtMillis <= previous.recordedAtMillis) return false
        if (sample.latitude == previous.latitude && sample.longitude == previous.longitude) return false
        val latitudeDelta = Math.toRadians(sample.latitude - previous.latitude)
        val longitudeDelta = Math.toRadians(sample.longitude - previous.longitude)
        val a = sin(latitudeDelta / 2).pow(2) + cos(Math.toRadians(previous.latitude)) * cos(Math.toRadians(sample.latitude)) * sin(longitudeDelta / 2).pow(2)
        val distanceMeters = 2 * 6_371_000.0 * asin(sqrt(a.coerceIn(0.0, 1.0)))
        val elapsedSeconds = (sample.recordedAtMillis - previous.recordedAtMillis) / 1000.0
        return distanceMeters / elapsedSeconds <= 100.0
    }
}
