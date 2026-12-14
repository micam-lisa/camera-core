package org.micam.lisa.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StillSizeSelectorTest {

    private val advertised = listOf(
        9248 to 6936, 3472 to 3472, 3280 to 2464, 2592 to 1944, 1920 to 1440, 1280 to 960,
    )

    @Test
    fun exactMatch_returnedAsIs() {
        assertEquals(1920 to 1440, StillSizeSelector.clamp(1920, 1440, advertised))
    }

    @Test
    fun unadvertisedRequest_clampsUpToNextAdvertised() {
        // 4000x3000 (12.0 MP) is not advertised; smallest advertised size with
        // >= 12 MP pixels is 3472x3472 (~12.05 MP), below 9248x6936 (~64 MP).
        assertEquals(3472 to 3472, StillSizeSelector.clamp(4000, 3000, advertised))
    }

    @Test
    fun oversizedRequest_clampsDownToLargestAdvertised() {
        assertEquals(9248 to 6936, StillSizeSelector.clamp(20000, 15000, advertised))
    }

    @Test
    fun betweenSizes_picksSmallestHigher() {
        // 3000x2250 (~6.75 MP) sits between 2592x1944 (~5 MP) and 3280x2464 (~8 MP).
        assertEquals(3280 to 2464, StillSizeSelector.clamp(3000, 2250, advertised))
    }

    @Test
    fun emptyAdvertised_returnsNull() {
        assertNull(StillSizeSelector.clamp(1920, 1440, emptyList()))
    }
}
