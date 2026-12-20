package app.spherecam.core.capture

import app.spherecam.core.grid.GridPlan
import app.spherecam.core.math.Quat
import app.spherecam.core.session.CaptureSection
import app.spherecam.core.session.FrameRecord
import app.spherecam.core.session.SessionFile
import app.spherecam.core.session.SessionStatus
import app.spherecam.core.session.toDto

// Nanoseconds per millisecond conversion factor.
private const val NS_PER_MS = 1_000_000L

/**
 * Metadata emitted by the still capture pipeline when a JPEG frame finishes writing to disk.
 */
data class StillResult(
    val relativeFile: String,
    val exposureTimeNs: Long,
    val iso: Int,
    val focusDistanceDiopters: Double,
    val sensorTimestampNs: Long?,
    val timestampsComparable: Boolean,
    val exposureFiles: List<String>? = null,
    val burstStartNs: Long? = null,
    val burstEndNs: Long? = null
)

/**
 * Pure session orchestrator pairing live IMU samples with captured stills to emit [FrameRecord]s
 * and update [SessionFile] descriptors.
 *
 * **Mutability & thread confinement:** this class is MUTABLE and NOT thread-safe; callers must
 * confine all calls (`onSample`, `addFrame`, `removeLast`, `toSessionFile`) to the single capture
 * coordinator thread/executor.
 */
class CaptureSession(
    private val plan: GridPlan,
    private val startHeadingDeg: Double,
    existingFrames: List<FrameRecord> = emptyList()
) {
    private val averager = QuatAverager()
    private val recordedFrames = existingFrames.toMutableList()
    private val nodeIdToIndex: Map<String, Int> = plan.nodes.associate { it.nodeId to it.id }

    val frames: List<FrameRecord>
        get() = recordedFrames.toList()

    fun onSample(timestampNs: Long, q: Quat) {
        averager.push(timestampNs, q)
    }

    fun addFrame(nodeId: Int, still: StillResult, nowNs: Long): FrameRecord {
        require(nodeId in plan.nodes.indices) {
            "nodeId=$nodeId out of bounds [0, ${plan.nodes.size})"
        }
        val node = plan.nodes[nodeId]
        val padNs = CaptureTuning.QUAT_WINDOW_PAD_MS * NS_PER_MS
        val fallbackNs = CaptureTuning.QUAT_FALLBACK_WINDOW_MS * NS_PER_MS

        val quat = (
            if (still.timestampsComparable &&
                still.burstStartNs != null &&
                still.burstEndNs != null
            ) {
                val startNs = still.burstStartNs - padNs
                val endNs = still.burstEndNs.coerceAtLeast(still.burstStartNs) + padNs
                averager.averageOver(startNs, endNs)
            } else if (still.timestampsComparable && still.sensorTimestampNs != null) {
                val startNs = still.sensorTimestampNs - padNs
                val endNs = still.sensorTimestampNs + still.exposureTimeNs.coerceAtLeast(0L) + padNs
                averager.averageOver(startNs, endNs)
            } else {
                averager.averageOver(nowNs - fallbackNs, nowNs)
            }
        ) ?: averager.latest() ?: Quat.IDENTITY

        val record = FrameRecord(
            id = recordedFrames.size,
            nodeId = node.nodeId,
            ring = node.ring,
            index = node.index,
            plannedYawDeg = node.yawDeg,
            plannedPitchDeg = node.pitchDeg,
            file = still.relativeFile,
            exposureFiles = still.exposureFiles?.takeIf { it.isNotEmpty() },
            quat = quat.toDto(),
            capturedAtElapsedNs = nowNs,
            exposureTimeNs = still.exposureTimeNs,
            iso = still.iso,
            focusDistanceDiopters = still.focusDistanceDiopters,
            neighbors = emptyList()
        )
        recordedFrames.add(record)
        return record
    }

    fun removeLast(): FrameRecord? {
        if (recordedFrames.isEmpty()) return null
        return recordedFrames.removeAt(recordedFrames.lastIndex)
    }

    fun capturedNodeIds(): Set<Int> {
        val result = LinkedHashSet<Int>(recordedFrames.size)
        for (frame in recordedFrames) {
            val mapped = frame.nodeId?.let { nodeIdToIndex[it] }
                ?: plan.nodes.firstOrNull { it.ring == frame.ring && it.index == frame.index }?.id
            if (mapped != null) {
                result.add(mapped)
            }
        }
        return result
    }

    fun toSessionFile(base: SessionFile): SessionFile {
        val hasCapturedBrackets = recordedFrames.any { !it.exposureFiles.isNullOrEmpty() }
        val updatedCapture = (base.capture ?: CaptureSection()).copy(
            hdr = hasCapturedBrackets,
            overlapTarget = plan.overlapTarget,
            portraitHFovDeg = plan.portraitHFovDeg,
            portraitVFovDeg = plan.portraitVFovDeg,
            startHeadingDeg = startHeadingDeg,
            plannedFrameCount = plan.nodes.size
        )
        return base.copy(
            status = SessionStatus.CAPTURING,
            capture = updatedCapture,
            frames = recordedFrames.toList()
        )
    }
}
