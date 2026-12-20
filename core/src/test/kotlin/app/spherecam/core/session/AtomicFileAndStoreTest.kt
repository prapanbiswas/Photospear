package app.spherecam.core.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import kotlin.io.path.createTempDirectory

class AtomicFileAndStoreTest {

    private class SimulatedCrashException(stage: AtomicWriteStage) :
        RuntimeException("Simulated crash at $stage")

    @Test
    fun crashAtEachWriteStageAlwaysLeavesReadableSession() {
        val tempRoot = createTempDirectory("spherecam_atomic_test").toFile()
        try {
            val v1 = sampleSession("20261122T101530Z_aa0001", SessionStatus.CAPTURING, frameCount = 1)
            val v2 = sampleSession("20261122T101530Z_aa0001", SessionStatus.CAPTURED, frameCount = 2)

            for (crashStage in AtomicWriteStage.entries) {
                val subDir = File(tempRoot, crashStage.name)
                val target = File(subDir, "session.json")

                // Commit clean v1 first.
                AtomicFile.writeAtomically(target, SessionJson.encode(v1))

                // Simulate crash during v2 write at crashStage.
                val caught = runCatching {
                    AtomicFile.writeAtomically(target, SessionJson.encode(v2)) { stage ->
                        if (stage == crashStage) throw SimulatedCrashException(stage)
                    }
                }.exceptionOrNull()
                assertTrue(caught is SimulatedCrashException)

                val recovered = AtomicFile.readParsedWithRecovery(target) { SessionJson.decode(it) }
                assertNotNull("Must recover readable session after crash at $crashStage", recovered)
                when (crashStage) {
                    AtomicWriteStage.AFTER_TMP_SYNC -> assertEquals(v1, recovered)
                    AtomicWriteStage.AFTER_BACKUP_RENAME -> assertEquals(v2, recovered)
                    AtomicWriteStage.AFTER_FINAL_MOVE -> assertEquals(v2, recovered)
                }

                // Also verify .prev fallback if both target and .tmp were corrupt after v2 started.
                if (crashStage != AtomicWriteStage.AFTER_TMP_SYNC) {
                    target.writeText("{corrupt", StandardCharsets.UTF_8)
                    AtomicFile.tmpFileFor(target).writeText("{corrupt", StandardCharsets.UTF_8)
                    val fallbackPrev = AtomicFile.readParsedWithRecovery(target) { SessionJson.decode(it) }
                    assertEquals(v1, fallbackPrev)
                }
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun fileSessionStoreCreateReadWriteDeleteAndSkipCorruptFoldersWithLog() {
        val tempRoot = createTempDirectory("spherecam_store_test").toFile()
        try {
            val logged = ArrayList<String>()
            val store = FileSessionStore(tempRoot) { logged.add(it) }

            val s1 = sampleSession("20261122T101530Z_ok0001", SessionStatus.CAPTURED, frameCount = 3)
            store.create(s1)
            assertEquals(s1, store.read(s1.sessionId))

            val frame0 = store.frameFile(s1.sessionId, 0)
            assertEquals("f000.jpg", frame0.name)
            assertEquals("frames", frame0.parentFile.name)

            val updated = s1.copy(status = SessionStatus.DONE)
            store.write(updated)
            assertEquals(SessionStatus.DONE, store.read(s1.sessionId)?.status)

            // Create a corrupt folder with unreadable session.json.
            val corruptDir = File(tempRoot, "corrupt_session")
            corruptDir.mkdirs()
            File(corruptDir, "session.json").writeText("{not-json", StandardCharsets.UTF_8)

            val list = store.list()
            assertEquals(1, list.size)
            assertEquals(s1.sessionId, list.first().sessionId)
            assertTrue("Expected corrupt folder warning log", logged.any { it.contains("corrupt_session") })

            assertTrue(store.delete(s1.sessionId))
            assertFalse(store.sessionDir(s1.sessionId).exists())
            assertNull(store.read(s1.sessionId))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    private fun sampleSession(id: String, status: SessionStatus, frameCount: Int): SessionFile =
        SessionFile(
            sessionId = id,
            createdAtEpochMs = 1_795_000_000_000L,
            status = status,
            frames = (0 until frameCount).map { idx ->
                FrameRecord(
                    id = idx,
                    file = "frames/f${idx.toString().padStart(3, '0')}.jpg",
                    quat = QuatDto(1.0, 0.0, 0.0, 0.0)
                )
            }
        )
}
