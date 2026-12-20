package app.spherecam.core.math

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI

class Vec3Test {

    private val eps = 1e-9

    @Test
    fun arithmeticDotCrossAndNormalizationWorkCorrectly() {
        val a = Vec3(3.0, 4.0, 0.0)
        val b = Vec3(0.0, 0.0, 2.0)

        assertEquals(Vec3(3.0, 4.0, 2.0), a + b)
        assertEquals(Vec3(3.0, 4.0, -2.0), a - b)
        assertEquals(Vec3(6.0, 8.0, 0.0), a * 2.0)
        assertEquals(5.0, a.norm(), eps)
        assertEquals(0.0, a.dot(b), eps)
        assertEquals(Vec3(0.0, 0.0, 1.0), Vec3.UNIT_X.cross(Vec3.UNIT_Y))
        val normA = a.normalized()
        assertEquals(0.6, normA.x, eps)
        assertEquals(0.8, normA.y, eps)
        assertEquals(0.0, normA.z, eps)
        assertEquals(Vec3.ZERO, Vec3.ZERO.normalized())
    }

    @Test
    fun angleToIsStableAcrossZero90And180Degrees() {
        assertEquals(0.0, Vec3.UNIT_X.angleTo(Vec3.UNIT_X), eps)
        assertEquals(PI / 2.0, Vec3.UNIT_X.angleTo(Vec3.UNIT_Y), eps)
        assertEquals(PI, Vec3.UNIT_X.angleTo(-Vec3.UNIT_X), eps)

        // Very small perturbation (~1e-7 rad) would lose precision with raw acos.
        val tiny = Vec3(1.0, 1e-7, 0.0).normalized()
        assertEquals(1e-7, Vec3.UNIT_X.angleTo(tiny), 1e-12)
        assertEquals(0.0, Vec3.ZERO.angleTo(Vec3.UNIT_Y), eps)
    }
}
