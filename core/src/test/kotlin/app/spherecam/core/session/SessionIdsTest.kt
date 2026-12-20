package app.spherecam.core.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SessionIdsTest {

    @Test
    fun generated1000IdsAreUniqueWellFormattedAndChronologicallySortable() {
        val rnd = Random(42)
        val baseEpochMs = 1_795_342_530_000L
        val pattern = Regex("""^\d{8}T\d{6}Z_[0-9a-z]{6}$""")

        val ids = (0 until 1000).map { idx ->
            // Advance by 1 second per entry so timestamp prefix strictly increases.
            SessionIds.newId(nowEpochMs = baseEpochMs + idx * 1000L, rnd = rnd)
        }

        assertEquals(1000, ids.toSet().size)
        for (id in ids) {
            assertTrue("ID '$id' failed format regex", pattern.matches(id))
        }
        assertEquals(ids, ids.sorted())
    }
}
