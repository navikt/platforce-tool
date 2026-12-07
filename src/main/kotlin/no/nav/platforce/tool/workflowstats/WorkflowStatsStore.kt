package no.nav.platforce.tool.workflowstats

import no.nav.platforce.tool.db.PostgresDatabase
import no.nav.platforce.tool.db.WorkflowJobsTable
import no.nav.platforce.tool.db.WorkflowRunsTable
import no.nav.platforce.tool.db.WorkflowStatsCoverageTable
import org.jetbrains.exposed.sql.JoinType
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.SqlExpressionBuilder.between
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList
import org.jetbrains.exposed.sql.batchUpsert
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.upsert
import java.time.Instant
import java.time.LocalDate

interface WorkflowStatsStore {
    fun coverage(
        from: LocalDate,
        to: LocalDate,
    ): Set<Pair<String, LocalDate>>

    fun save(
        repository: String,
        day: LocalDate,
        runs: List<WorkflowRunRecord>,
        jobs: List<WorkflowJobRecord>,
    )

    fun runs(
        from: LocalDate,
        to: LocalDate,
    ): List<WorkflowRunRecord>

    fun jobs(
        from: LocalDate,
        to: LocalDate,
    ): List<WorkflowJobRecord>
}

class DatabaseWorkflowStatsStore(
    private val now: () -> Instant = Instant::now,
) : WorkflowStatsStore {
    fun createTables() {
        transaction(PostgresDatabase.database) {
            SchemaUtils.create(WorkflowRunsTable, WorkflowJobsTable, WorkflowStatsCoverageTable)
        }
    }

    override fun coverage(
        from: LocalDate,
        to: LocalDate,
    ): Set<Pair<String, LocalDate>> =
        transaction(PostgresDatabase.database) {
            WorkflowStatsCoverageTable
                .selectAll()
                .where { WorkflowStatsCoverageTable.day.between(from, to) }
                .map { it[WorkflowStatsCoverageTable.repository] to it[WorkflowStatsCoverageTable.day] }
                .toSet()
        }

    override fun save(
        repository: String,
        day: LocalDate,
        runs: List<WorkflowRunRecord>,
        jobs: List<WorkflowJobRecord>,
    ) {
        transaction(PostgresDatabase.database) {
            WorkflowRunsTable.batchUpsert(runs) { run ->
                this[WorkflowRunsTable.id] = run.id
                this[WorkflowRunsTable.repository] = run.repository
                this[WorkflowRunsTable.workflowFile] = run.workflowFile
                this[WorkflowRunsTable.workflowName] = run.workflowName
                this[WorkflowRunsTable.event] = run.event
                this[WorkflowRunsTable.branch] = run.branch
                this[WorkflowRunsTable.conclusion] = run.conclusion
                this[WorkflowRunsTable.runAttempt] = run.runAttempt
                this[WorkflowRunsTable.day] = run.day
                this[WorkflowRunsTable.createdAt] = run.createdAt
                this[WorkflowRunsTable.startedAt] = run.startedAt
                this[WorkflowRunsTable.updatedAt] = run.updatedAt
                this[WorkflowRunsTable.htmlUrl] = run.htmlUrl
            }
            val runIds = runs.map { it.id }
            if (runIds.isNotEmpty()) WorkflowJobsTable.deleteWhere { runId inList runIds }
            WorkflowJobsTable.batchUpsert(jobs) { job ->
                this[WorkflowJobsTable.id] = job.id
                this[WorkflowJobsTable.runId] = job.runId
                this[WorkflowJobsTable.repository] = job.repository
                this[WorkflowJobsTable.name] = job.name
                this[WorkflowJobsTable.conclusion] = job.conclusion
                this[WorkflowJobsTable.runnerLabels] = job.runnerLabels.joinToString(",")
                this[WorkflowJobsTable.createdAt] = job.createdAt
                this[WorkflowJobsTable.startedAt] = job.startedAt
                this[WorkflowJobsTable.completedAt] = job.completedAt
            }
            WorkflowStatsCoverageTable.upsert {
                it[WorkflowStatsCoverageTable.repository] = repository
                it[WorkflowStatsCoverageTable.day] = day
                it[collectedAt] = now()
            }
        }
    }

    override fun runs(
        from: LocalDate,
        to: LocalDate,
    ): List<WorkflowRunRecord> =
        transaction(PostgresDatabase.database) {
            WorkflowRunsTable
                .selectAll()
                .where { WorkflowRunsTable.day.between(from, to) }
                .map { it.toRun() }
        }

    override fun jobs(
        from: LocalDate,
        to: LocalDate,
    ): List<WorkflowJobRecord> =
        transaction(PostgresDatabase.database) {
            WorkflowJobsTable
                .join(WorkflowRunsTable, JoinType.INNER, WorkflowJobsTable.runId, WorkflowRunsTable.id)
                .selectAll()
                .where { WorkflowRunsTable.day.between(from, to) }
                .map { it.toJob() }
        }

    private fun ResultRow.toRun() =
        WorkflowRunRecord(
            id = this[WorkflowRunsTable.id],
            repository = this[WorkflowRunsTable.repository],
            workflowFile = this[WorkflowRunsTable.workflowFile],
            workflowName = this[WorkflowRunsTable.workflowName],
            event = this[WorkflowRunsTable.event],
            branch = this[WorkflowRunsTable.branch],
            conclusion = this[WorkflowRunsTable.conclusion],
            runAttempt = this[WorkflowRunsTable.runAttempt],
            day = this[WorkflowRunsTable.day],
            createdAt = this[WorkflowRunsTable.createdAt],
            startedAt = this[WorkflowRunsTable.startedAt],
            updatedAt = this[WorkflowRunsTable.updatedAt],
            htmlUrl = this[WorkflowRunsTable.htmlUrl],
        )

    private fun ResultRow.toJob() =
        WorkflowJobRecord(
            id = this[WorkflowJobsTable.id],
            runId = this[WorkflowJobsTable.runId],
            repository = this[WorkflowJobsTable.repository],
            name = this[WorkflowJobsTable.name],
            conclusion = this[WorkflowJobsTable.conclusion],
            runnerLabels = this[WorkflowJobsTable.runnerLabels].split(",").filter(String::isNotBlank),
            createdAt = this[WorkflowJobsTable.createdAt],
            startedAt = this[WorkflowJobsTable.startedAt],
            completedAt = this[WorkflowJobsTable.completedAt],
        )
}
