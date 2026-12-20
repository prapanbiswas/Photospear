package app.spherecam.core.capture

import app.spherecam.core.math.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.tan

class OverlayProjectionTest {

    @Test
    fun visibleTangentsHandleBothCoverFitCropCases() {
        // Portrait phone screen 1080x2400 with 51.5 x 66 deg FOV -> aspect narrower than FOV -> sides cropped.
        val croppedSides = OverlayProjection.visibleTangents(51.5, 66.0, 1080f, 2400f)
        val expectedTV = tan(Math.toRadians(66.0) * 0.5)
        assertEquals(expectedTV, croppedSides.tanV, 1e-9)
        assertEquals(expectedTV * (1080.0 / 2400.0), croppedSides.tanH, 1e-9)

        // Wide viewport 2000x1000 with 51.5 x 66 deg FOV -> aspect wider than FOV -> top/bottom cropped.
        val croppedTopBottom = OverlayProjection.visibleTangents(51.5, 66.0, 2000f, 1000f)
        val expectedTH = tan(Math.toRadians(51.5) * 0.5)
        assertEquals(expectedTH, croppedTopBottom.tanH, 1e-9)
        assertEquals(expectedTH / 2.0, croppedTopBottom.tanV, 1e-9)
    }

    @Test
    fun projectPlacesForwardAtCenterEdgeAtTanHAndBehindNotInFront() {
        val w = 1080f
        val h = 1920f
        val vis = OverlayProjection.visibleTangents(51.5, 66.0, w, h)

        val center = OverlayProjection.project(Vec3(0.0, 0.0, -1.0), w, h, vis.tanH, vis.tanV)
        assertTrue(center.inFront)
        assertTrue(center.onScreen)
        assertEquals(w * 0.5f, center.x, 1e-3f)
        assertEquals(h * 0.5f, center.y, 1e-3f)

        val rightEdge = OverlayProjection.project(Vec3(vis.tanH, 0.0, -1.0), w, h, vis.tanH, vis.tanV)
        assertTrue(rightEdge.inFront)
        assertTrue(rightEdge.onScreen)
        assertEquals(w, rightEdge.x, 1e-3f)
        assertEquals(h * 0.5f, rightEdge.y, 1e-3f)

        val offScreen = OverlayProjection.project(Vec3(vis.tanH * 1.5, 0.0, -1.0), w, h, vis.tanH, vis.tanV)
        assertTrue(offScreen.inFront)
        assertFalse(offScreen.onScreen)

        val behind = OverlayProjection.project(Vec3(0.0, 0.0, 1.0), w, h, vis.tanH, vis.tanV)
        assertFalse(behind.inFront)
        assertFalse(behind.onScreen)
    }

    @Test
    fun edgeGuidanceComputesInsetPositionsAndAnglesForAllFourDirectionsAndDeadBehind() {
        val w = 1000f
        val h = 2000f
        val m = 40f

        val right = OverlayProjection.edgeGuidance(Vec3(1.0, 0.0, -0.5), w, h, m)
        assertEquals(w - m, right.x, 1e-3f)
        assertEquals(h * 0.5f, right.y, 1e-3f)
        assertEquals(0f, right.angleDeg, 1e-3f)

        val up = OverlayProjection.edgeGuidance(Vec3(0.0, 1.0, -0.5), w, h, m)
        assertEquals(w * 0.5f, up.x, 1e-3f)
        assertEquals(m, up.y, 1e-3f)
        assertEquals(-90f, up.angleDeg, 1e-3f)

        val left = OverlayProjection.edgeGuidance(Vec3(-1.0, 0.0, -0.5), w, h, m)
        assertEquals(m, left.x, 1e-3f)
        assertEquals(h * 0.5f, left.y, 1e-3f)
        assertEquals(180f, kotlin.math.abs(left.angleDeg), 1e-3f)

        val down = OverlayProjection.edgeGuidance(Vec3(0.0, -1.0, -0.5), w, h, m)
        assertEquals(w * 0.5f, down.x, 1e-3f)
        assertEquals(h - m, down.y, 1e-3f)
        assertEquals(90f, down.angleDeg, 1e-3f)

        // Behind camera uses planar direction (not flipped by z > 0); dead behind points straight down.
        val behindRight = OverlayProjection.edgeGuidance(Vec3(1.0, 0.0, 1.0), w, h, m)
        assertEquals(w - m, behindRight.x, 1e-3f)
        assertEquals(0f, behindRight.angleDeg, 1e-3f)

        val deadBehind = OverlayProjection.edgeGuidance(Vec3(0.0, 0.0, 1.0), w, h, m)
        assertEquals(w * 0.5f, deadBehind.x, 1e-3f)
        assertEquals(h - m, deadBehind.y, 1e-3f)
        assertEquals(90f, deadBehind.angleDeg, 1e-3f)
    }
}
