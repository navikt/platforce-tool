package no.nav.platforce.tool.workflowstats

import mu.KotlinLogging
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil

class WorkflowStatsService(
    private val client: WorkflowRunsClient,
    private val store: WorkflowStatsStore,
    private val repositories: () -> Set<String>,
    private val clock: Clock = Clock.system(WORKFLOW_STATS_ZONE),
    private val backfillDays: Int = 14,
    private val metrics: WorkflowMetricsObserver = PrometheusWorkflowMetrics,
    private val dailyAt: LocalTime = LocalTime.of(3, 0),
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable -> Thread(runnable, "workflow-stats").apply { isDaemon = true } },
) {
    private val log = KotlinLogging.logger { }
    private val running = AtomicBoolean(false)
    private val state = AtomicReference(WorkflowStatsCollectorStatus())

    fun status(): WorkflowStatsCollectorStatus = state.get()

    fun startScheduler(initialDelay: Duration = Duration.ofMinutes(2)) {
        executor.schedule({ collectNow() }, initialDelay.toMillis(), TimeUnit.MILLISECONDS)
        scheduleDaily()
    }

    private fun scheduleDaily() {
        val now = ZonedDateTime.now(clock)
        val next = now.with(dailyAt).let { if (it.isAfter(now)) it else it.plusDays(1) }
        state.updateAndGet { it.copy(nextScheduledAt = next.toInstant().toString()) }
        executor.schedule({
            try {
                collectNow()
            } finally {
                scheduleDaily()
            }
        }, Duration.between(now, next).toMillis(), TimeUnit.MILLISECONDS)
    }

    fun collect(): Boolean {
        if (!begin()) return false
        executor.execute { runCollection() }
        return true
    }

    internal fun collectNow() {
        if (begin()) runCollection()
    }

    private fun begin(): Boolean {
        if (!running.compareAndSet(false, true)) return false
        state.updateAndGet {
            WorkflowStatsCollectorStatus(running = true, startedAt = Instant.now(clock).toString(), nextScheduledAt = it.nextScheduledAt)
        }
        return true
    }

    private fun runCollection() {
        try {
            val to = LocalDate.now(clock).minusDays(1)
            val from = to.minusDays(backfillDays - 1L)
            val days = generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(to) }.toList()
            val targets = repositories().sorted()
            val covered = store.coverage(from, to)
            state.updateAndGet { it.copy(repositoriesTotal = targets.size) }
            targets.forEach { repository ->
                days.filter { (repository to it) !in covered }.forEach { day -> collect(repository, day) }
                state.updateAndGet { it.copy(repositoriesDone = it.repositoriesDone + 1) }
            }
            log.info { "Workflow stats collected for ${targets.size} repositories: ${state.get().runsCollected} runs" }
        } catch (failure: Exception) {
            log.warn(failure) { "Workflow stats collection failed" }
            state.updateAndGet { it.copy(error = failure.message ?: failure::class.simpleName) }
        } finally {
            state.updateAndGet { it.copy(running = false, finishedAt = Instant.now(clock).toString()) }
            running.set(false)
        }
    }

    private fun collect(
        repository: String,
        day: LocalDate,
    ) {
        try {
            val runs = client.listCompletedRuns(repository, day)
            val jobs = runs.flatMap { client.listJobs(repository, it.id) }
            store.save(repository, day, runs, jobs)
            try {
                metrics.observe(runs, jobs)
            } catch (failure: Exception) {
                log.warn(failure) { "Could not record workflow metrics for $repository on $day" }
            }
            state.updateAndGet { it.copy(runsCollected = it.runsCollected + runs.size) }
        } catch (failure: Exception) {
            log.warn(failure) { "Could not collect workflow stats for $repository on $day" }
            state.updateAndGet { it.copy(failures = (it.failures + "$repository $day: ${failure.message}").takeLast(50)) }
        }
    }

    fun stats(days: Int): WorkflowStatsResponse {
        val to = LocalDate.now(clock).minusDays(1)
        val from = to.minusDays(days - 1L)
        val dayList = generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(to) }.toList()
        val jobsByRun = store.jobs(from, to).groupBy { it.runId }
        val repositories =
            store
                .runs(from, to)
                .groupBy { it.repository }
                .toSortedMap()
                .map { (repository, runs) ->
                    RepositoryWorkflowStats(
                        repository,
                        runs
                            .groupBy { it.workflowFile }
                            .toSortedMap()
                            .map { (file, workflowRuns) -> workflowStats(file, workflowRuns, dayList, jobsByRun) },
                    )
                }
        return WorkflowStatsResponse(from.toString(), to.toString(), dayList.map(LocalDate::toString), repositories, status())
    }
}

private val FAILED_CONCLUSIONS = setOf("failure", "timed_out", "startup_failure")

internal fun workflowStats(
    file: String,
    runs: List<WorkflowRunRecord>,
    days: List<LocalDate>,
    jobsByRun: Map<Long, List<WorkflowJobRecord>>,
): WorkflowStats {
    val successful = runs.filter { it.conclusion == "success" }
    val jobs = runs.flatMap { jobsByRun[it.id].orEmpty() }.filter { it.startedAt != null && it.conclusion != "skipped" }
    val byDay = runs.groupBy { it.day }
    return WorkflowStats(
        workflowFile = file,
        workflowName = runs.maxBy { it.createdAt }.workflowName,
        runs = runs.size,
        successes = successful.size,
        failures = runs.count { it.conclusion in FAILED_CONCLUSIONS },
        duration = summarize(successful.map { it.durationSeconds() }),
        queue = summarize(jobs.mapNotNull { it.queueSeconds() }),
        daily =
            days.map { day ->
                val dayRuns = byDay[day].orEmpty()
                WorkflowDailyStats(
                    day.toString(),
                    dayRuns.size,
                    dayRuns.count { it.conclusion in FAILED_CONCLUSIONS },
                    summarize(dayRuns.filter { it.conclusion == "success" }.map { it.durationSeconds() }).medianSeconds,
                )
            },
        jobs =
            jobs
                .groupBy { it.name }
                .map { (name, named) ->
                    WorkflowJobStats(
                        name,
                        named.size,
                        summarize(named.filter { it.conclusion == "success" }.mapNotNull { it.durationSeconds() }),
                        summarize(named.mapNotNull { it.queueSeconds() }),
                    )
                }.sortedByDescending { it.duration.medianSeconds ?: 0 },
    )
}

internal fun summarize(seconds: List<Long>): DurationSummary {
    val sorted = seconds.sorted()
    return DurationSummary(sorted.size, sorted.percentile(0.5), sorted.percentile(0.9))
}

private fun List<Long>.percentile(p: Double): Long? = if (isEmpty()) null else this[(ceil(p * size).toInt() - 1).coerceIn(indices)]

private fun WorkflowRunRecord.durationSeconds(): Long = Duration.between(startedAt, updatedAt).seconds.coerceAtLeast(0)

private fun WorkflowJobRecord.durationSeconds(): Long? =
    if (startedAt == null || completedAt == null) null else Duration.between(startedAt, completedAt).seconds.coerceAtLeast(0)

private fun WorkflowJobRecord.queueSeconds(): Long? = startedAt?.let { Duration.between(createdAt, it).seconds.coerceAtLeast(0) }
