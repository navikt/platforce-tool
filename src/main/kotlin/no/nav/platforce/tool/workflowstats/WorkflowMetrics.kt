package no.nav.platforce.tool.workflowstats

import no.nav.platforce.tool.internal.Metrics
import java.time.Duration

fun interface WorkflowMetricsObserver {
    fun observe(
        runs: List<WorkflowRunRecord>,
        jobs: List<WorkflowJobRecord>,
    )
}

object PrometheusWorkflowMetrics : WorkflowMetricsObserver {
    override fun observe(
        runs: List<WorkflowRunRecord>,
        jobs: List<WorkflowJobRecord>,
    ) {
        legacyWorkflowObservations(runs, jobs).forEach { observation ->
            when (observation) {
                is LegacyWorkflowObservation.Run -> {
                    Metrics.observeWorkflowDuration(
                        observation.repo,
                        observation.branch,
                        observation.name,
                        observation.event,
                        observation.conclusion,
                        observation.path,
                        observation.seconds.toDouble(),
                    )
                }

                is LegacyWorkflowObservation.Job -> {
                    Metrics.observeJobDuration(
                        observation.repo,
                        observation.branch,
                        observation.name,
                        observation.workflowName,
                        observation.conclusion,
                        observation.seconds.toDouble(),
                    )
                }
            }
        }
    }
}

internal sealed interface LegacyWorkflowObservation {
    data class Run(
        val repo: String,
        val branch: String,
        val name: String,
        val event: String,
        val conclusion: String,
        val path: String,
        val seconds: Long,
    ) : LegacyWorkflowObservation

    data class Job(
        val repo: String,
        val branch: String,
        val name: String,
        val workflowName: String,
        val conclusion: String,
        val seconds: Long,
    ) : LegacyWorkflowObservation
}

// Matches the label values of the retired sf-github-metrics webhook so existing dashboards keep working.
internal fun legacyWorkflowObservations(
    runs: List<WorkflowRunRecord>,
    jobs: List<WorkflowJobRecord>,
): List<LegacyWorkflowObservation> {
    val jobsByRun = jobs.groupBy { it.runId }
    return runs.sortedBy { it.updatedAt }.flatMap { run ->
        val repo = run.repository.substringAfter("/")
        val branch = run.branch ?: "unknown-branch"
        val runObservation =
            LegacyWorkflowObservation.Run(
                repo,
                branch,
                run.workflowName,
                run.event.ifBlank { "unknown-event" },
                run.conclusion ?: "unknown-conclusion",
                ".github/workflows/${run.workflowFile}",
                Duration.between(run.startedAt, run.updatedAt).seconds,
            )
        val jobObservations =
            jobsByRun[run.id]
                .orEmpty()
                .filter { it.startedAt != null && it.completedAt != null }
                .sortedBy { it.completedAt }
                .map { job ->
                    LegacyWorkflowObservation.Job(
                        repo,
                        branch,
                        job.name,
                        run.workflowName,
                        job.conclusion ?: "unknown-conclusion",
                        Duration.between(job.startedAt, job.completedAt).seconds,
                    )
                }
        jobObservations + runObservation
    }
}
