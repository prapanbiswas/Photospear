package app.spherecam.data

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StorageUsageTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun measureReturnsZerosWhenSessionsDirectoryDoesNotExist() = runTest {
        val sessionsDir = File(tempFolder.root, "sessions")
        val storage = StorageUsage(sessionsDir)

        val stats = storage.measure()

        assertEquals(0L, stats.totalSessionBytes)
        assertEquals(0L, stats.stitchedRawBytes)
        assertEquals(0, stats.stitchedSessionsWithRawCount)

        val afterDelete = storage.deleteRawFramesOfStitchedSpheres()
        assertEquals(0L, afterDelete.totalSessionBytes)
    }

    @Test
    fun deleteRawFramesRemovesOnlyStitchedSessionFramesAndPreservesOutputs() = runTest {
        val sessionsDir = File(tempFolder.root, "sessions").apply { mkdirs() }

        // Session 1: stitched (has non-empty out/pano.jpg) + raw frames
        val s1 = File(sessionsDir, "s1").apply { mkdirs() }
        val s1Out = File(s1, "out/pano.jpg").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(120))
        }
        val s1Frame = File(s1, "frames/f000.jpg").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(500))
        }

        // Session 2: raw only (no out/pano.jpg)
        val s2 = File(sessionsDir, "s2").apply { mkdirs() }
        val s2Frame = File(s2, "frames/f000.jpg").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(300))
        }

        val storage = StorageUsage(sessionsDir)
        val before = storage.measure()
        assertEquals(920L, before.totalSessionBytes)
        assertEquals(500L, before.stitchedRawBytes)
        assertEquals(1, before.stitchedSessionsWithRawCount)

        val after = storage.deleteRawFramesOfStitchedSpheres()
        assertFalse(s1Frame.exists())
        assertTrue(s1Out.exists())
        assertTrue(s2Frame.exists())
        assertEquals(420L, after.totalSessionBytes)
        assertEquals(0L, after.stitchedRawBytes)
        assertEquals(0, after.stitchedSessionsWithRawCount)
    }
}
