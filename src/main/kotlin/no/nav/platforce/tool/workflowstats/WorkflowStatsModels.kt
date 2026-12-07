package no.nav.platforce.tool.workflowstats

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

val WORKFLOW_STATS_ZONE: ZoneId = ZoneId.of("Europe/Oslo")

val DEPLOY_WORKFLOW_FILES = setOf("deploy.yml", "workflow.yml", "rebuild.yml")

data class WorkflowRunRecord(
    val id: Long,
    val repository: String,
    val workflowFile: String,
    val workflowName: String,
    val event: String,
    val branch: String?,
    val conclusion: String?,
    val runAttempt: Int,
    val day: LocalDate,
    val createdAt: Instant,
    val startedAt: Instant,
    val updatedAt: Instant,
    val htmlUrl: String,
)

data class WorkflowJobRecord(
    val id: Long,
    val runId: Long,
    val repository: String,
    val name: String,
    val conclusion: String?,
    val runnerLabels: List<String>,
    val createdAt: Instant,
    val startedAt: Instant?,
    val completedAt: Instant?,
)

data class WorkflowStatsCollectorStatus(
    val running: Boolean = false,
    val startedAt: String? = null,
    val finishedAt: String? = null,
    val nextScheduledAt: String? = null,
    val repositoriesTotal: Int = 0,
    val repositoriesDone: Int = 0,
    val runsCollected: Int = 0,
    val failures: List<String> = emptyList(),
    val error: String? = null,
)

data class DurationSummary(
    val count: Int,
    val medianSeconds: Long?,
    val p90Seconds: Long?,
)

data class WorkflowDailyStats(
    val day: String,
    val runs: Int,
    val failures: Int,
    val medianSeconds: Long?,
)

data class WorkflowJobStats(
    val name: String,
    val runs: Int,
    val duration: DurationSummary,
    val queue: DurationSummary,
)

data class WorkflowStats(
    val workflowFile: String,
    val workflowName: String,
    val runs: Int,
    val successes: Int,
    val failures: Int,
    val duration: DurationSummary,
    val queue: DurationSummary,
    val daily: List<WorkflowDailyStats>,
    val jobs: List<WorkflowJobStats>,
)

data class RepositoryWorkflowStats(
    val repository: String,
    val workflows: List<WorkflowStats>,
)

data class WorkflowStatsResponse(
    val from: String,
    val to: String,
    val days: List<String>,
    val repositories: List<RepositoryWorkflowStats>,
    val collector: WorkflowStatsCollectorStatus,
)
