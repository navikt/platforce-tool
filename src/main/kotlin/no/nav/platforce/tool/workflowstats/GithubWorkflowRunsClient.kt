package no.nav.platforce.tool.workflowstats

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import no.nav.platforce.tool.github.GithubAccessTokenHandler
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit

interface WorkflowRunsClient {
    fun listCompletedRuns(
        repository: String,
        day: LocalDate,
    ): List<WorkflowRunRecord>

    fun listJobs(
        repository: String,
        runId: Long,
    ): List<WorkflowJobRecord>
}

class GithubWorkflowRunsClient(
    private val tokenHandler: GithubAccessTokenHandler,
    private val httpClient: OkHttpClient,
) : WorkflowRunsClient {
    override fun listCompletedRuns(
        repository: String,
        day: LocalDate,
    ): List<WorkflowRunRecord> {
        val from = day.atStartOfDay(WORKFLOW_STATS_ZONE).toInstant()
        val to =
            day
                .plusDays(1)
                .atStartOfDay(WORKFLOW_STATS_ZONE)
                .toInstant()
                .minusSeconds(1)
        val created = "${from.truncatedTo(ChronoUnit.SECONDS)}..${to.truncatedTo(ChronoUnit.SECONDS)}"
        return paginate(
            repository,
            "actions/runs",
            "workflow_runs",
            mapOf(
                "created" to created,
                "status" to "completed",
                "exclude_pull_requests" to "true",
            ),
        ).mapNotNull { run -> run.toRunRecord(repository, day) }
    }

    override fun listJobs(
        repository: String,
        runId: Long,
    ): List<WorkflowJobRecord> =
        paginate(repository, "actions/runs/$runId/jobs", "jobs", mapOf("filter" to "latest"))
            .map { job -> job.toJobRecord(repository, runId) }

    private fun paginate(
        repository: String,
        path: String,
        field: String,
        query: Map<String, String>,
    ): List<JsonObject> {
        val (owner, repo) = repository.split("/")
        val results = mutableListOf<JsonObject>()
        var page = 1
        do {
            val url =
                "https://api.github.com/repos/$owner/$repo/$path"
                    .toHttpUrl()
                    .newBuilder()
                    .apply { query.forEach { (name, value) -> addQueryParameter(name, value) } }
                    .addQueryParameter("per_page", "100")
                    .addQueryParameter("page", page.toString())
                    .build()
            val (entries, total) =
                httpClient.newCall(request(url.toString())).execute().use { response ->
                    check(response.isSuccessful) { "Could not list $path for $repository: HTTP ${response.code}" }
                    val body = JsonParser.parseString(response.body.string()).asJsonObject
                    body[field].asJsonArray.map { it.asJsonObject } to body["total_count"].asInt
                }
            results += entries
            page++
        } while (entries.size == 100 && results.size < total && page <= 10)
        return results
    }

    private fun request(url: String): Request =
        Request
            .Builder()
            .url(url)
            .header("Authorization", "Bearer ${tokenHandler.accessToken}")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .build()
}

internal fun JsonObject.toRunRecord(
    repository: String,
    day: LocalDate,
): WorkflowRunRecord? {
    val file = string("path")?.substringBefore("@")?.substringAfterLast("/") ?: return null
    if (file !in DEPLOY_WORKFLOW_FILES) return null
    val createdAt = instant("created_at") ?: return null
    return WorkflowRunRecord(
        id = this["id"].asLong,
        repository = repository,
        workflowFile = file,
        workflowName = string("name") ?: file,
        event = string("event").orEmpty(),
        branch = string("head_branch"),
        conclusion = string("conclusion"),
        runAttempt = this["run_attempt"]?.takeUnless { it.isJsonNull }?.asInt ?: 1,
        day = day,
        createdAt = createdAt,
        startedAt = instant("run_started_at") ?: createdAt,
        updatedAt = instant("updated_at") ?: createdAt,
        htmlUrl = string("html_url").orEmpty(),
    )
}

internal fun JsonObject.toJobRecord(
    repository: String,
    runId: Long,
): WorkflowJobRecord =
    WorkflowJobRecord(
        id = this["id"].asLong,
        runId = runId,
        repository = repository,
        name = string("name").orEmpty(),
        conclusion = string("conclusion"),
        runnerLabels =
            this["labels"]
                ?.takeUnless { it.isJsonNull }
                ?.asJsonArray
                ?.map(JsonElement::getAsString)
                .orEmpty(),
        createdAt = checkNotNull(instant("created_at") ?: instant("started_at")) { "Job without timestamps" },
        startedAt = instant("started_at"),
        completedAt = instant("completed_at"),
    )

private fun JsonObject.string(name: String): String? = this[name]?.takeUnless { it.isJsonNull }?.asString

private fun JsonObject.instant(name: String): Instant? = string(name)?.let(Instant::parse)
