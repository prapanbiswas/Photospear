package app.spherecam.core.session

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Atomic file write stages exposed for deterministic crash-recovery unit tests.
 */
enum class AtomicWriteStage {
    /** After writing and `fd.sync()` of `<name>.tmp`, before rotating `target -> <name>.prev`. */
    AFTER_TMP_SYNC,
    /** After moving existing `target -> <name>.prev`, while `target` is absent before moving `.tmp`. */
    AFTER_BACKUP_RENAME,
    /** After moving `<name>.tmp -> target` atomically. */
    AFTER_FINAL_MOVE
}

/**
 * Crash-resilient atomic file persistence using same-directory `.tmp` + `fd.sync()` + `.prev` backup
 * + `Files.move(..., ATOMIC_MOVE)`.
 */
object AtomicFile {

    private const val TMP_SUFFIX = ".tmp"
    private const val PREV_SUFFIX = ".prev"

    fun tmpFileFor(target: File): File = File(target.parentFile, "${target.name}$TMP_SUFFIX")

    fun prevFileFor(target: File): File = File(target.parentFile, "${target.name}$PREV_SUFFIX")

    fun writeAtomically(
        file: File,
        bytes: ByteArray,
        stageHook: ((AtomicWriteStage) -> Unit)? = null
    ) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = tmpFileFor(file)
        val prev = prevFileFor(file)

        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
        stageHook?.invoke(AtomicWriteStage.AFTER_TMP_SYNC)

        if (file.exists()) {
            Files.move(
                file.toPath(),
                prev.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
            stageHook?.invoke(AtomicWriteStage.AFTER_BACKUP_RENAME)
        } else {
            stageHook?.invoke(AtomicWriteStage.AFTER_BACKUP_RENAME)
        }

        Files.move(
            tmp.toPath(),
            file.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE
        )
        stageHook?.invoke(AtomicWriteStage.AFTER_FINAL_MOVE)
    }

    /**
     * Reads [file] with recovery: tries `target`, then a valid `.tmp`, then `.prev`.
     */
    fun readWithRecovery(
        file: File,
        validator: (ByteArray) -> Boolean = { it.isNotEmpty() }
    ): ByteArray? {
        val candidates = listOf(file, tmpFileFor(file), prevFileFor(file))
        for (candidate in candidates) {
            if (!candidate.exists() || !candidate.isFile) continue
            val bytes = runCatching { candidate.readBytes() }.getOrNull() ?: continue
            val isValid = runCatching { validator(bytes) }.getOrDefault(false)
            if (isValid) {
                return bytes
            }
        }
        return null
    }

    /**
     * Reads and parses [file] with recovery (`target` -> `.tmp` -> `.prev`), returning `null`
     * only if none of the three files exist or parse cleanly.
     */
    fun <T> readParsedWithRecovery(
        file: File,
        parser: (ByteArray) -> T
    ): T? {
        val candidates = listOf(file, tmpFileFor(file), prevFileFor(file))
        for (candidate in candidates) {
            if (!candidate.exists() || !candidate.isFile) continue
            val parsed = runCatching { parser(candidate.readBytes()) }.getOrNull()
            if (parsed != null) {
                return parsed
            }
        }
        return null
    }
}
