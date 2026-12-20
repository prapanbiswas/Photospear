package app.spherecam.core.stitch

import app.spherecam.core.session.SessionStatus

data class SessionDeleteTarget(
    val sessionId: String,
    val status: SessionStatus,
    val mediaUri: String?
)

data class DeletePlan(
    val sessionIdsToDelete: Set<String>,
    val jobsToCancel: List<String>,
    val jobsToRemove: List<String>,
    val exportedMediaUris: List<String>
) {
    val hasActiveJobs: Boolean
        get() = jobsToCancel.isNotEmpty() || jobsToRemove.isNotEmpty()

    val hasExportedPhotos: Boolean
        get() = exportedMediaUris.isNotEmpty()

    companion object {
        fun build(
            targets: List<SessionDeleteTarget>,
            jobs: List<StitchJob>
        ): DeletePlan {
            if (targets.isEmpty()) {
                return DeletePlan(
                    sessionIdsToDelete = emptySet(),
                    jobsToCancel = emptyList(),
                    jobsToRemove = emptyList(),
                    exportedMediaUris = emptyList()
                )
            }

            val selectedIds = targets.mapTo(LinkedHashSet()) { it.sessionId }
            val jobsToCancel = ArrayList<String>()
            val jobsToRemove = ArrayList<String>()

            for (job in jobs) {
                if (job.sessionId !in selectedIds) continue
                when (job.state) {
                    JobState.RUNNING -> jobsToCancel.add(job.jobId)
                    JobState.QUEUED -> jobsToRemove.add(job.jobId)
                    JobState.DONE,
                    JobState.FAILED,
                    JobState.CANCELLED -> jobsToRemove.add(job.jobId)
                }
            }

            val exportedUris = targets
                .asSequence()
                .filter { it.status == SessionStatus.DONE && !it.mediaUri.isNullOrBlank() }
                .mapNotNull { it.mediaUri?.trim()?.takeIf(String::isNotEmpty) }
                .distinct()
                .toList()

            return DeletePlan(
                sessionIdsToDelete = selectedIds,
                jobsToCancel = jobsToCancel,
                jobsToRemove = jobsToRemove,
                exportedMediaUris = exportedUris
            )
        }
    }
}
