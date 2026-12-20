package app.spherecam

import app.spherecam.core.CoreVersion
import org.junit.Assert.assertEquals
import org.junit.Test

class AppScaffoldTest {

    @Test
    fun appSeesCoreModuleVersion() {
        assertEquals(1, CoreVersion.SESSION_SCHEMA_VERSION)
        assertEquals("spherecam-core", CoreVersion.NAME)
    }
}
