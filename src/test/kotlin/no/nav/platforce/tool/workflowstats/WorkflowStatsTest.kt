package no.nav.platforce.tool.workflowstats

import no.nav.platforce.tool.github.GithubAccessTokenHandler
import no.nav.platforce.tool.nais.RunningApplication
import no.nav.platforce.tool.nais.RunningDeployments
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate

class WorkflowStatsTest {
    private val day = LocalDate.parse("2026-12-06")

    private fun client(reply: (Request) -> String) =
        GithubWorkflowRunsClient(
            object : GithubAccessTokenHandler {
                override val accessToken = "synthetic-token"
            },
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    Response
                        .Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("Synthetic")
                        .body(reply(request).toResponseBody("application/json".toMediaType()))
                        .build()
                }.build(),
        )

    private fun runJson(
        id: Long,
        path: String,
    ) = """{"id":$id,"name":"Build and deploy","path":"$path","event":"push","head_branch":"main","conclusion":"success",
        "run_attempt":2,"created_at":"2026-12-06T08:00:00Z","run_started_at":"2026-12-06T08:01:00Z",
        "updated_at":"2026-12-06T08:06:00Z","html_url":"https://github.com/example/app/actions/runs/$id"}"""

    @Test
    fun `runs are listed for the Oslo calendar day and filtered to deploy workflows`() {
        val requests = mutableListOf<Request>()
        val runs =
            client { request ->
                requests += request
                """{"total_count":3,"workflow_runs":[${runJson(1, ".github/workflows/deploy.yml")},
                ${runJson(2, ".github/workflows/codeql.yml")},${runJson(3, ".github/workflows/rebuild.yml@refs/heads/main")}]}"""
            }.listCompletedRuns("example/app", day)

        assertEquals("/repos/example/app/actions/runs", requests.single().url.encodedPath)
        assertEquals("2026-12-05T23:00:00Z..2026-12-06T22:59:59Z", requests.single().url.queryParameter("created"))
        assertEquals("completed", requests.single().url.queryParameter("status"))
        assertEquals("Bearer synthetic-token", requests.single().header("Authorization"))
        assertEquals(listOf(1L to "deploy.yml", 3L to "rebuild.yml"), runs.map { it.id to it.workflowFile })
        assertEquals(Instant.parse("2026-12-06T08:01:00Z"), runs.first().startedAt)
        assertEquals(2, runs.first().runAttempt)
    }

    @Test
    fun `jobs use the latest attempt and keep queue and runner details`() {
        val requests = mutableListOf<Request>()
        val jobs =
            client { request ->
                requests += request
                """{"total_count":1,"jobs":[{"id":10,"name":"build","conclusion":"success","labels":["ubuntu-latest"],
                "created_at":"2026-12-06T08:01:00Z","started_at":"2026-12-06T08:01:30Z","completed_at":"2026-12-06T08:04:00Z"}]}"""
            }.listJobs("example/app", 1)

        assertEquals("/repos/example/app/actions/runs/1/jobs", requests.single().url.encodedPath)
        assertEquals("latest", requests.single().url.queryParameter("filter"))
        assertEquals(listOf("ubuntu-latest"), jobs.single().runnerLabels)
        assertEquals(1L, jobs.single().runId)
    }

    @Test
    fun `collection backfills only uncovered repository days and retries failures later`() {
        val store = MemoryWorkflowStatsStore()
        store.covered += "example/app" to day
        val requested = mutableListOf<Pair<String, LocalDate>>()
        val client =
            object : WorkflowRunsClient {
                override fun listCompletedRuns(
                    repository: String,
                    day: LocalDate,
                ): List<WorkflowRunRecord> {
                    requested += repository to day
                    check(repository != "example/broken") { "HTTP 403" }
                    return listOf(run(day.toEpochDay(), repository, day))
                }

                override fun listJobs(
                    repository: String,
                    runId: Long,
                ) = listOf(job(runId * 10, runId, repository))
            }
        val observed = mutableListOf<Long>()
        val service =
            WorkflowStatsService(
                client,
                store,
                { setOf("example/app", "example/broken") },
                Clock.fixed(Instant.parse("2026-12-07T10:00:00Z"), WORKFLOW_STATS_ZONE),
                backfillDays = 2,
                metrics = { runs, _ -> observed += runs.map { it.id } },
            )

        service.collectNow()

        assertEquals(
            listOf("example/app" to day.minusDays(1), "example/broken" to day.minusDays(1), "example/broken" to day),
            requested,
        )
        assertEquals(setOf("example/app" to day, "example/app" to day.minusDays(1)), store.covered)
        assertEquals(1, store.runs.size)
        assertEquals(1, store.jobs.size)
        assertEquals(store.runs.map { it.id }, observed)
        val status = service.status()
        assertFalse(status.running)
        assertEquals(2, status.repositoriesDone)
        assertEquals(1, status.runsCollected)
        assertEquals(2, status.failures.size)
        assertTrue(status.failures.first().startsWith("example/broken"))
    }

    @Test
    fun `stats summarize successful durations, job queues and daily trend`() {
        val store = MemoryWorkflowStatsStore()
        listOf(60L, 120L, 180L, 600L).forEachIndexed { index, seconds ->
            store.runs += run(index.toLong(), "example/app", day, seconds = seconds)
            store.jobs += job(index * 10L, index.toLong(), "example/app", queueSeconds = index * 10L)
            store.jobs += job(index * 10L + 1, index.toLong(), "example/app", name = "optional", conclusion = "skipped")
        }
        store.runs += run(9, "example/app", day.minusDays(1), conclusion = "failure", seconds = 5)
        val service =
            WorkflowStatsService(
                object : WorkflowRunsClient {
                    override fun listCompletedRuns(
                        repository: String,
                        day: LocalDate,
                    ) = error("unused")

                    override fun listJobs(
                        repository: String,
                        runId: Long,
                    ) = error("unused")
                },
                store,
                { emptySet() },
                Clock.fixed(Instant.parse("2026-12-07T10:00:00Z"), WORKFLOW_STATS_ZONE),
            )

        val stats = service.stats(3)

        assertEquals(listOf("2026-12-04", "2026-12-05", "2026-12-06"), stats.days)
        val workflow =
            stats.repositories
                .single()
                .workflows
                .single()
        assertEquals(5, workflow.runs)
        assertEquals(4, workflow.successes)
        assertEquals(1, workflow.failures)
        assertEquals(DurationSummary(4, 120, 600), workflow.duration)
        assertEquals(DurationSummary(4, 10, 30), workflow.queue)
        assertEquals(listOf(0, 1, 4), workflow.daily.map { it.runs })
        assertNull(workflow.daily.first().medianSeconds)
        assertEquals(120L, workflow.daily.last().medianSeconds)
        assertEquals(listOf("build"), workflow.jobs.map { it.name })
    }

    @Test
    fun `legacy metrics use the retired webhook labels and observe jobs before their run in completion order`() {
        val later = run(2, "example/app", day, seconds = 300).copy(updatedAt = Instant.parse("2026-12-06T12:00:00Z"))
        val earlier = run(1, "example/app", day, seconds = 120).copy(branch = null, conclusion = null, event = "")
        val unfinished = job(12, 1, "example/app", name = "never-started").copy(startedAt = null)
        val observations =
            legacyWorkflowObservations(
                listOf(later, earlier),
                listOf(job(11, 1, "example/app", name = "deploy"), unfinished, job(21, 2, "example/app", conclusion = "failure")),
            )

        assertEquals(
            listOf(
                LegacyWorkflowObservation.Job("app", "unknown-branch", "deploy", "Deploy", "success", 30),
                LegacyWorkflowObservation.Run(
                    "app",
                    "unknown-branch",
                    "Deploy",
                    "unknown-event",
                    "unknown-conclusion",
                    ".github/workflows/deploy.yml",
                    120,
                ),
                LegacyWorkflowObservation.Job("app", "main", "build", "Deploy", "failure", 30),
            ),
            observations.take(3),
        )
        assertEquals(
            LegacyWorkflowObservation.Run("app", "main", "Deploy", "push", "success", ".github/workflows/deploy.yml", 18000),
            observations.last(),
        )
    }

    @Test
    fun `deployed repositories combine users, respect their ignores and survive Nais failures`() {
        val repositories =
            deployedRepositories(
                users = { listOf("a@nav.no", "b@nav.no", "broken@nav.no") },
                deployments = { user ->
                    check(user != "broken@nav.no")
                    RunningDeployments(
                        listOf("team"),
                        listOf("example/one", "example/two", "example/private").map { application(it) },
                    )
                },
                accessible = { listOf("example/one", "example/two") },
                ignored = { user -> if (user == "a@nav.no") listOf("example/two") else listOf("example/one") },
            )

        assertEquals(setOf("example/one", "example/two"), repositories)
    }

    private fun application(repository: String) =
        RunningApplication(
            team = "team",
            name = repository.substringAfter("/"),
            environment = "prod-gcp",
            repository = repository,
            instances = 1,
            readyInstances = 1,
            images = emptyList(),
            deploymentTime = null,
        )

    private fun run(
        id: Long,
        repository: String,
        day: LocalDate,
        conclusion: String = "success",
        seconds: Long = 60,
    ): WorkflowRunRecord {
        val started = day.atTime(8, 0).atZone(WORKFLOW_STATS_ZONE).toInstant()
        return WorkflowRunRecord(
            id,
            repository,
            "deploy.yml",
            "Deploy",
            "push",
            "main",
            conclusion,
            1,
            day,
            started,
            started,
            started.plusSeconds(seconds),
            "https://github.com/$repository/actions/runs/$id",
        )
    }

    private fun job(
        id: Long,
        runId: Long,
        repository: String,
        name: String = "build",
        conclusion: String = "success",
        queueSeconds: Long = 0,
    ): WorkflowJobRecord {
        val created = Instant.parse("2026-12-06T08:00:00Z")
        return WorkflowJobRecord(
            id,
            runId,
            repository,
            name,
            conclusion,
            listOf("ubuntu-latest"),
            created,
            created.plusSeconds(queueSeconds),
            created.plusSeconds(queueSeconds + 30),
        )
    }
}
