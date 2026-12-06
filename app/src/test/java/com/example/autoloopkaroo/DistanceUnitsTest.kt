package com.example.autoloopkaroo

import com.example.autoloopkaroo.data.DistanceUnits
import org.junit.Assert.assertEquals
import org.junit.Test

class DistanceUnitsTest {
    @Test fun `metres or feet`() {
        assertEquals("120 m", DistanceUnits.short(120f, imperial = false))
        assertEquals("394 ft", DistanceUnits.short(120f, imperial = true))
        assertEquals("33 ft", DistanceUnits.short(10f, imperial = true))
    }
}
