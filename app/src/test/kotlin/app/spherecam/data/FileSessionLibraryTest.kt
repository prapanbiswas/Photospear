package app.spherecam.data

import app.spherecam.core.session.FileSessionStore
import app.spherecam.core.session.SessionStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class FileSessionLibraryTest {

    @Test
    fun libraryPersistsAllSessionStatusesAcrossFreshInstancesAndDeletesFromDisk() = runTest {
        val tempRoot = createTempDirectory("spherecam_library_test").toFile()
        try {
            val store = FileSessionStore(tempRoot)
            val baseTime = 1_795_000_000_000L
            SessionStatus.entries.forEachIndexed { idx, status ->
                store.create(
                    app.spherecam.core.session.SessionFile(
                        sessionId = "20261122T10153${idx}Z_lib$idx",
                        createdAtEpochMs = baseTime + idx * 1_000L,
                        status = status
                    )
                )
            }
            val expectedCount = SessionStatus.entries.size

            val lib1 = FileSessionLibrary(
                store = store,
                scope = this,
                sessionsRoot = tempRoot,
                ioDispatcher = Dispatchers.Unconfined
            )
            lib1.refresh()
            val list1 = lib1.sessions.value
            assertEquals(expectedCount, list1.size)
            assertEquals(SessionStatus.entries.toSet(), list1.map { it.status }.toSet())

            // Re-instantiating simulates killing and restarting the app.
            val lib2 = FileSessionLibrary(
                store = FileSessionStore(tempRoot),
                scope = this,
                sessionsRoot = tempRoot,
                ioDispatcher = Dispatchers.Unconfined
            )
            lib2.refresh()
            assertEquals(expectedCount, lib2.sessions.value.size)

            val deleteId = list1.first().sessionId
            lib2.delete(setOf(deleteId))
            assertEquals(expectedCount - 1, lib2.sessions.value.size)
            assertFalse(File(tempRoot, deleteId).exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun unfinishedSessionsExcludesActiveCaptureAndCleansOldTinyOrphansOnly() = runTest {
        val tempRoot = createTempDirectory("spherecam_orphan_test").toFile()
        try {
            val store = FileSessionStore(tempRoot)
            val nowMs = 2_000_000_000_000L
            val eightDaysAgoMs = nowMs - 8L * 24L * 60L * 60L * 1000L
            val threeDaysAgoMs = nowMs - 3L * 24L * 60L * 60L * 1000L

            fun frame(id: Int) = app.spherecam.core.session.FrameRecord(
                id = id,
                file = "frames/f00$id.jpg",
                quat = app.spherecam.core.session.QuatDto(1.0, 0.0, 0.0, 0.0)
            )

            // 1. Old (< 3 frames) CAPTURING -> should be deleted by orphan cleanup.
            store.create(
                app.spherecam.core.session.SessionFile(
                    sessionId = "20261101T100000Z_old2",
                    createdAtEpochMs = eightDaysAgoMs,
                    status = SessionStatus.CAPTURING,
                    frames = listOf(frame(0), frame(1))
                )
            )
            // 2. Old (>= 3 frames) CAPTURING -> kept!
            store.create(
                app.spherecam.core.session.SessionFile(
                    sessionId = "20261101T100000Z_old3",
                    createdAtEpochMs = eightDaysAgoMs,
                    status = SessionStatus.CAPTURING,
                    frames = listOf(frame(0), frame(1), frame(2))
                )
            )
            // 3. Recent (< 3 frames) CAPTURING -> kept!
            store.create(
                app.spherecam.core.session.SessionFile(
                    sessionId = "20261106T100000Z_new1",
                    createdAtEpochMs = threeDaysAgoMs,
                    status = SessionStatus.CAPTURING,
                    frames = listOf(frame(0))
                )
            )

            val lib = FileSessionLibrary(
                store = store,
                scope = this,
                sessionsRoot = tempRoot,
                ioDispatcher = Dispatchers.Unconfined,
                nowEpochMs = { nowMs }
            )
            lib.refresh()
            assertEquals(3, lib.unfinishedSessions.value.size)

            // Marking old3 active removes it from unfinishedSessions without deleting it.
            lib.setActiveCaptureSession("20261101T100000Z_old3")
            assertEquals(
                setOf("20261101T100000Z_old2", "20261106T100000Z_new1"),
                lib.unfinishedSessions.value.map { it.sessionId }.toSet()
            )

            val deletedCount = lib.cleanupOrphanSessions()
            assertEquals(1, deletedCount)
            assertFalse(File(tempRoot, "20261101T100000Z_old2").exists())
            assertTrue(File(tempRoot, "20261101T100000Z_old3").exists())
            assertTrue(File(tempRoot, "20261106T100000Z_new1").exists())
            assertEquals(listOf("20261106T100000Z_new1"), lib.unfinishedSessions.value.map { it.sessionId })
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun cleanupExpiredFailedWorkDeletesOnlyOldFailedWorkDirs() = runTest {
        val tempRoot = createTempDirectory("spherecam_failed_work_test").toFile()
        try {
            val store = FileSessionStore(tempRoot)
            val nowMs = 2_000_000_000_000L
            val eightDaysAgoMs = nowMs - 8L * 24L * 60L * 60L * 1000L
            val twoDaysAgoMs = nowMs - 2L * 24L * 60L * 60L * 1000L

            // Old FAILED session with work/ -> cleaned.
            store.create(
                app.spherecam.core.session.SessionFile(
                    sessionId = "20261101T100000Z_fail_old",
                    createdAtEpochMs = eightDaysAgoMs,
                    status = SessionStatus.FAILED
                )
            )
            val oldFailDir = store.sessionDir("20261101T100000Z_fail_old")
            val oldWork = File(oldFailDir, "work").apply { mkdirs() }
            File(oldWork, "tmp.bin").writeText("old")
            File(oldFailDir, "stitch_report.json").writeText("{}")
            oldWork.setLastModified(eightDaysAgoMs)
            File(oldFailDir, "session.json").setLastModified(eightDaysAgoMs)
            oldFailDir.setLastModified(eightDaysAgoMs)

            // Recent FAILED session with work/ -> spared.
            store.create(
                app.spherecam.core.session.SessionFile(
                    sessionId = "20261108T100000Z_fail_new",
                    createdAtEpochMs = twoDaysAgoMs,
                    status = SessionStatus.FAILED
                )
            )
            val newFailDir = store.sessionDir("20261108T100000Z_fail_new")
            val newWork = File(newFailDir, "work").apply { mkdirs() }
            File(newWork, "tmp.bin").writeText("new")
            newWork.setLastModified(twoDaysAgoMs)
            File(newFailDir, "session.json").setLastModified(twoDaysAgoMs)
            newFailDir.setLastModified(twoDaysAgoMs)

            val lib = FileSessionLibrary(
                store = store,
                scope = this,
                sessionsRoot = tempRoot,
                ioDispatcher = Dispatchers.Unconfined,
                nowEpochMs = { nowMs }
            )
            val cleaned = lib.cleanupExpiredFailedWork()
            assertEquals(1, cleaned)
            assertFalse(oldWork.exists())
            assertTrue(File(oldFailDir, "stitch_report.json").exists())
            assertTrue(newWork.exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
