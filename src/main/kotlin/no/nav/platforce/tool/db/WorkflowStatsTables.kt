package no.nav.platforce.tool.db

import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.javatime.date
import org.jetbrains.exposed.sql.javatime.timestamp

object WorkflowRunsTable : Table("workflow_runs") {
    val id = long("id")
    val repository = varchar("repository", 300)
    val workflowFile = varchar("workflow_file", 100)
    val workflowName = text("workflow_name")
    val event = varchar("event", 100)
    val branch = text("branch").nullable()
    val conclusion = varchar("conclusion", 50).nullable()
    val runAttempt = integer("run_attempt")
    val day = date("day").index()
    val createdAt = timestamp("created_at")
    val startedAt = timestamp("started_at")
    val updatedAt = timestamp("updated_at")
    val htmlUrl = text("html_url")
    override val primaryKey = PrimaryKey(id)
}

object WorkflowJobsTable : Table("workflow_jobs") {
    val id = long("id")
    val runId = long("run_id").index()
    val repository = varchar("repository", 300)
    val name = text("name")
    val conclusion = varchar("conclusion", 50).nullable()
    val runnerLabels = text("runner_labels")
    val createdAt = timestamp("created_at")
    val startedAt = timestamp("started_at").nullable()
    val completedAt = timestamp("completed_at").nullable()
    override val primaryKey = PrimaryKey(id)
}

object WorkflowStatsCoverageTable : Table("workflow_stats_coverage") {
    val repository = varchar("repository", 300)
    val day = date("day")
    val collectedAt = timestamp("collected_at")
    override val primaryKey = PrimaryKey(repository, day)
}
