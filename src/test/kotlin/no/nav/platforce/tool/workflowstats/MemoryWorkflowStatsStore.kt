package no.nav.platforce.tool.workflowstats

import java.time.Instant
import java.time.LocalDate

internal class MemoryWorkflowStatsStore : WorkflowStatsStore {
    val covered = mutableSetOf<Pair<String, LocalDate>>()
    val runs = mutableListOf<WorkflowRunRecord>()
    val jobs = mutableListOf<WorkflowJobRecord>()

    override fun coverage(
        from: LocalDate,
        to: LocalDate,
    ) = covered.filter { !it.second.isBefore(from) && !it.second.isAfter(to) }.toSet()

    override fun save(
        repository: String,
        day: LocalDate,
        runs: List<WorkflowRunRecord>,
        jobs: List<WorkflowJobRecord>,
    ) {
        this.runs += runs
        this.jobs += jobs
        covered += repository to day
    }

    override fun runs(
        from: LocalDate,
        to: LocalDate,
    ) = runs.filter { !it.day.isBefore(from) && !it.day.isAfter(to) }

    override fun jobs(
        from: LocalDate,
        to: LocalDate,
    ): List<WorkflowJobRecord> {
        val ids = runs(from, to).map { it.id }.toSet()
        return jobs.filter { it.runId in ids }
    }
}

internal class SyntheticWorkflowRunsClient : WorkflowRunsClient {
    override fun listCompletedRuns(
        repository: String,
        day: LocalDate,
    ): List<WorkflowRunRecord> {
        val seed = (repository.hashCode().toLong() and 0xffff) + day.toEpochDay()
        return (0 until (seed % 4).toInt() + 1).map { index ->
            val id = seed * 10 + index
            val started = day.atTime(8 + index, 0).atZone(WORKFLOW_STATS_ZONE).toInstant()
            val file = if (repository.endsWith("orders")) "workflow.yml" else "deploy.yml"
            WorkflowRunRecord(
                id,
                repository,
                file,
                "Build and deploy",
                "push",
                "main",
                if (id % 7 == 0L) "failure" else "success",
                1,
                day,
                started,
                started,
                started.plusSeconds(180 + (id % 5) * 60),
                "https://github.com/$repository/actions/runs/$id",
            )
        }
    }

    override fun listJobs(
        repository: String,
        runId: Long,
    ) = listOf("build" to 120L, "deploy-dev" to 60L, "deploy-prod" to 75L).mapIndexed { index, (name, seconds) ->
        val created = Instant.parse("2026-01-01T08:00:00Z").plusSeconds(index * 200L)
        val started = created.plusSeconds(runId % 20 + 2)
        WorkflowJobRecord(
            runId * 10 + index,
            runId,
            repository,
            name,
            "success",
            listOf("ubuntu-latest"),
            created,
            started,
            started.plusSeconds(seconds),
        )
    }
}
