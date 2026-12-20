package app.spherecam.core.stitch

import org.junit.Assert.assertEquals
import org.junit.Test

private const val MB = 1024L * 1024L

class MemoryProfileTest {

    @Test
    fun followsContractTiersAnd45PercentCap() {
        assertEquals(0, MemoryProfile.budgetMb(0L))
        assertEquals(225, MemoryProfile.budgetMb(500L * MB))
        assertEquals(300, MemoryProfile.budgetMb(1000L * MB))
        assertEquals(300, MemoryProfile.budgetMb(1199L * MB))
        assertEquals(500, MemoryProfile.budgetMb(1200L * MB))
        assertEquals(500, MemoryProfile.budgetMb(2499L * MB))
        assertEquals(900, MemoryProfile.budgetMb(2500L * MB))
        assertEquals(900, MemoryProfile.budgetMb(6000L * MB))
    }
}
