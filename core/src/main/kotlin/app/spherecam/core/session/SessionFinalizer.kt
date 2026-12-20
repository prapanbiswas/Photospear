package app.spherecam.core.session

import app.spherecam.core.grid.Adjacency
import app.spherecam.core.grid.CameraBasis

/**
 * Pure capture finalizer that computes symmetric geometric overlap neighbors from the actual
 * captured device quaternions and advances status to [SessionStatus.CAPTURED].
 */
object SessionFinalizer {

    fun finalizeCapture(
        session: SessionFile,
        portraitHFovDeg: Double,
        portraitVFovDeg: Double
    ): SessionFile {
        require(session.status == SessionStatus.CAPTURING || session.status == SessionStatus.CAPTURED) {
            "Cannot finalize capture in status=${session.status}"
        }
        if (session.frames.isEmpty()) {
            return session.copy(status = SessionStatus.CAPTURED)
        }

        val bases = session.frames.map { frame ->
            CameraBasis.fromQuaternion(frame.quat.toQuat())
        }
        val graph = Adjacency.buildNeighbors(
            bases = bases,
            hFovDeg = portraitHFovDeg,
            vFovDeg = portraitVFovDeg
        )

        val updatedFrames = session.frames.mapIndexed { idx, frame ->
            val remappedNeighbors = graph.neighbors[idx].map { edge ->
                NeighborDto(
                    id = session.frames[edge.id].id,
                    overlap = edge.overlap
                )
            }
            frame.copy(neighbors = remappedNeighbors)
        }

        return session.copy(
            status = SessionStatus.CAPTURED,
            frames = updatedFrames
        )
    }
}
