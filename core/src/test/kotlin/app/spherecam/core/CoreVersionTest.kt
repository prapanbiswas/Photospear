package app.spherecam.core

import org.junit.Assert.assertEquals
import org.junit.Test

class CoreVersionTest {

    @Test
    fun versionConstantsMatchContract() {
        assertEquals(1, CoreVersion.SESSION_SCHEMA_VERSION)
        assertEquals("spherecam-core", CoreVersion.NAME)
    }
}
