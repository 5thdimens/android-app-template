package com.example.architecture.domain
import org.junit.Assert.assertThrows
import org.junit.Test
class LocationSampleTest {
    @Test fun rejectsInvalidCoordinates() {
        assertThrows(IllegalArgumentException::class.java) { LocationSample(Double.NaN, 0.0, 0) }
        assertThrows(IllegalArgumentException::class.java) { LocationSample(0.0, 181.0, 0) }
        LocationSample(-90.0, 180.0, 0)
    }
}
