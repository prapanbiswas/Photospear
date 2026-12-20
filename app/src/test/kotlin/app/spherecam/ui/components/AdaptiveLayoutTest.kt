package app.spherecam.ui.components

import android.view.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveLayoutTest {

    @Test
    fun `widthClassForDp maps breakpoints at 600 and 840 dp`() {
        assertEquals(WindowWidthClass.COMPACT, widthClassForDp(360))
        assertEquals(WindowWidthClass.COMPACT, widthClassForDp(599))
        assertEquals(WindowWidthClass.MEDIUM, widthClassForDp(600))
        assertEquals(WindowWidthClass.MEDIUM, widthClassForDp(839))
        assertEquals(WindowWidthClass.EXPANDED, widthClassForDp(840))
        assertEquals(WindowWidthClass.EXPANDED, widthClassForDp(1280))
    }

    @Test
    fun `isNaturalLandscapeFromRotation detects tablet natural orientation`() {
        // Natural landscape tablet held at ROTATION_0 (wide) or ROTATION_90 (tall)
        assertTrue(isNaturalLandscapeFromRotation(Surface.ROTATION_0, 1280, 800))
        assertTrue(isNaturalLandscapeFromRotation(Surface.ROTATION_180, 1280, 800))
        assertTrue(isNaturalLandscapeFromRotation(Surface.ROTATION_90, 800, 1280))
        assertTrue(isNaturalLandscapeFromRotation(Surface.ROTATION_270, 800, 1280))

        // Natural portrait phone/foldable held at ROTATION_0 (tall) or ROTATION_90 (wide)
        assertFalse(isNaturalLandscapeFromRotation(Surface.ROTATION_0, 412, 915))
        assertFalse(isNaturalLandscapeFromRotation(Surface.ROTATION_90, 915, 412))
    }
}
