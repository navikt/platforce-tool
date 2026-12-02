package no.nav.platforce.tool.auto

import com.google.gson.JsonParser
import no.nav.platforce.tool.targets.AvailableVersion
import no.nav.platforce.tool.targets.AvailableVersions
import no.nav.platforce.tool.targets.TargetVersionsState
import no.nav.platforce.tool.targets.snapshot
import no.nav.platforce.tool.user.withUserCacheControl
import no.nav.platforce.tool.workflows.QueuedExecutor
import org.http4k.core.Method
import org.http4k.core.Request
import org.http4k.core.Status
import org.http4k.routing.routes
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

class AutoProcessTest {
    private class Operations : AutoOperations {
        val calls = mutableListOf<String>()
        var stored =
            TargetVersionsState(
                mutableMapOf("example.plugin" to "2.0"),
                mutableMapOf(
                    "example:library" to "1.0",
                    "example:ignored" to "1.0",
                ),
                "8.0",
                ignoredDependencies = setOf("example:ignored"),
            )
        var upgrade = true
        var upgradeReleaseDate: String? = "2024-01-01T00:00:00Z"
        var upgradeYoung = false
        var createPr = true
        var fail: String? = null
        var users = listOf("alice", "bob", "service-user")
        var onDependencies: () -> Unit = {}
        var onRefresh: () -> Unit = {}
        var onPullRequest: () -> Unit = {}

        private fun record(step: String) {
            calls += step
            if (fail ==
                step
            ) {
                throw AutoStopped(AutoReport("Stopped at $step; work is unfinished", "Synthetic vulnerability or incomplete check"))
            }
        }

        override fun targets(username: String): TargetVersionsState {
            record("targets:$username")
            return stored.snapshot()
        }

        override fun available(
            username: String,
            key: String,
            current: String,
            kind: String,
        ): AvailableVersions {
            record("available:${if (kind == "dependency") "" else "$kind:"}$key")
            val nextVersion = if (kind == "node") "1.2.0" else "1.2"
            return AvailableVersions(
                key,
                current,
                if (upgrade) {
                    listOf(
                        AvailableVersion(
                            nextVersion,
                            false,
                            false,
                            releaseDate = upgradeReleaseDate,
                            young = upgradeYoung,
                        ),
                        AvailableVersion(if (kind == "node") "2.0.0" else "2.0", false, true, releaseDate = upgradeReleaseDate),
                    )
                } else {
                    emptyList()
                },
            )
        }

        override fun saveTargets(
            username: String,
            expected: TargetVersionsState,
            updated: TargetVersionsState,
        ): List<String> {
            record("save:$username")
            check(stored == expected) { "Targets changed" }
            stored = updated.snapshot()
            return users
        }

        override fun scanDependencies(
            username: String,
            state: TargetVersionsState,
            checkActive: () -> Unit,
        ): AutoReport {
            record("dependencies")
            onDependencies()
            checkActive()
            return AutoReport("Dependencies checked")
        }

        override fun scanBoms(
            username: String,
            state: TargetVersionsState,
            checkActive: () -> Unit,
        ): AutoReport {
            record("boms")
            return AutoReport("BOMs checked")
        }

        override fun scanPlugins(
            username: String,
            state: TargetVersionsState,
            checkActive: () -> Unit,
        ): AutoReport {
            record("plugins")
            return AutoReport("Plugins checked")
        }

        override fun scanNode(
            username: String,
            state: TargetVersionsState,
            checkActive: () -> Unit,
        ): AutoReport {
            record("node")
            checkActive()
            return AutoReport("Node targets checked")
        }

        override fun refreshRepositories(
            username: String,
            state: TargetVersionsState,
            checkActive: () -> Unit,
        ): AutoReport {
            record("refresh")
            onRefresh()
            checkActive()
            return AutoReport("Repository inventories refreshed")
        }

        override fun repositories(): List<String> = listOf("example/updated", "example/current", "example/updated")

        override fun createPullRequest(
            username: String,
            state: TargetVersionsState,
            repository: String,
            checkActive: () -> Unit,
        ): AutoReport {
            record("pr:$repository")
            onPullRequest()
            return if (!createPr || repository.endsWith("current")) {
                AutoReport(
                    "No changes required",
                )
            } else {
                AutoReport("Pull request created", "Updated library", "https://github.com/$repository/pull/42")
            }
        }
    }

    @Test
    fun `only completed runs with PRs and stops with confirmed vulnerabilities notify after persistence`() {
        val cases =
            listOf(
                Operations() to AutoRunNotification(pullRequests = listOf("https://github.com/example/updated/pull/42")),
                Operations().apply { createPr = false } to null,
                Operations().apply {
                    onDependencies = { throw AutoStopped(AutoReport("Vulnerabilities found"), vulnerabilitiesFound = true) }
                } to AutoRunNotification(vulnerabilitiesFound = true),
                Operations().apply { fail = "dependencies" } to null,
                Operations().apply { onDependencies = { throw AutoInterrupted("Interrupted") } } to null,
                Operations().apply { onDependencies = { throw IOException("Failed") } } to null,
                Operations().apply {
                    onPullRequest =
                        { throw AutoStopped(AutoReport("PR cleanup failed", url = "https://github.com/example/repo/pull/9")) }
                } to
                    null,
            )
        cases.forEach { (operations, expected) ->
            val store = MemoryAutoRunStore()
            val executor = QueuedExecutor()
            val notifications = mutableListOf<AutoRunNotification>()
            val service =
                AutoProcessService(store, AutoWorkflow(operations), executor, notify = {
                    assertTrue(store.snapshot().run?.status in setOf(AutoRunStatus.COMPLETED, AutoRunStatus.STOPPED))
                    notifications += it
                })
            service.start("alice")
            executor.runNext()
            assertEquals(listOfNotNull(expected?.copy(runId = store.snapshot().run?.id)), notifications)
        }
    }

    @Test
    fun `notification failure cannot change or duplicate the persisted run outcome`() {
        listOf(false, true).forEach { vulnerable ->
            val operations =
                Operations().apply {
                    if (vulnerable) {
                        onDependencies = { throw AutoStopped(AutoReport("Vulnerabilities found"), vulnerabilitiesFound = true) }
                    }
                }
            val store = MemoryAutoRunStore()
            val executor = QueuedExecutor()
            var notifications = 0
            val service =
                AutoProcessService(store, AutoWorkflow(operations), executor, notify = {
                    notifications++
                    throw IOException("Webhook unavailable")
                })
            service.start("alice")
            executor.runNext()
            assertEquals(1, notifications)
            assertEquals(if (vulnerable) AutoRunStatus.STOPPED else AutoRunStatus.COMPLETED, service.snapshot().run?.status)
            assertEquals(
                1,
                service.snapshot().logs.count {
                    it.message ==
                        if (vulnerable) "Vulnerabilities found" else "Auto process finished normally"
                },
            )
        }
    }

    @Test
    fun `trigger returns immediately global overlap is rejected and completed reports survive service recreation`() {
        val store = MemoryAutoRunStore()
        val executor = QueuedExecutor()
        val operations = Operations()
        val service = AutoProcessService(store, AutoWorkflow(operations), executor)
        val handler =
            routes(
                *autoProcessRoutes(service, username = {
                    it.header("X-Test-User") ?: "service-user"
                }).toTypedArray(),
            ).withUserCacheControl()
        val trigger = Request(Method.GET, "/internal/triggerAuto")
        val response = handler(trigger)
        assertEquals(Status.OK, response.status)
        assertEquals("process started", response.bodyString())
        assertEquals("no-store", response.header("Cache-Control"))
        assertTrue(operations.calls.isEmpty())
        assertEquals(1, executor.queuedTasks)
        assertEquals(Status.CONFLICT, handler(trigger.header("X-Test-User", "bob")).status)
        val second = AutoProcessService(store, AutoWorkflow(operations), QueuedExecutor())
        assertNull(second.start("bob"))
        executor.runNext()
        assertEquals(AutoRunStatus.COMPLETED, second.snapshot().run?.status)
        assertEquals(
            listOf(
                "targets:service-user",
                "available:example:library",
                "save:service-user",
                "dependencies",
                "boms",
                "plugins",
                "node",
                "refresh",
                "pr:example/current",
                "pr:example/updated",
            ),
            operations.calls,
        )
        val logs = second.snapshot().logs
        assertTrue(logs.all { it.username == "service-user" && it.timestamp.isNotBlank() })
        assertTrue(logs.single { it.step == "Draft latest stable non-major versions" }.details!!.contains("example:library: 1.0 -> 1.2"))
        val saved = logs.single { it.step == "Save Target Versions" }
        assertEquals("Saved Target Versions as service-user", saved.message)
        assertEquals("Users in database:\nalice\nbob\nservice-user", saved.details)
        assertEquals("1.0", operations.stored.dependencies["example:ignored"])
        assertEquals("2.0", operations.stored.plugins["example.plugin"])
        assertEquals("example/updated", logs.single { it.url != null }.repository)
        assertEquals("https://github.com/example/updated/pull/42", logs.single { it.url != null }.url)
        assertEquals(listOf("example/updated"), logs.mapNotNull { it.repository })
        assertEquals("2 opted-in repositories checked; 1 pull requests created.", logs.last().details)
        assertEquals("Repository inventories refreshed", logs.single { it.step == "Refresh Dependency Scanner" }.message)
        assertNotNull(logs.last().details)
        assertNotNull(service.start("alice"))
    }

    @Test
    fun `started report captures sorted opt ins before asynchronous work and retains them after settings change`() {
        val repositories = mutableSetOf("example/z-repo", "example/a-repo")
        val store = MemoryAutoRunStore { repositories.toSet() }
        val executor = QueuedExecutor()
        val operations = Operations()
        val service = AutoProcessService(store, AutoWorkflow(operations), executor)
        service.start("alice")
        val started = service.snapshot().logs.single()
        assertEquals("Auto process started", started.message)
        assertEquals("Repositories opted in at start (2):\nexample/a-repo\nexample/z-repo", started.details)
        assertTrue(operations.calls.isEmpty())
        executor.runNext()
        repositories.clear()
        service.start("bob")
        val reports = service.snapshot().logs.filter { it.message == "Auto process started" }
        assertEquals(started, reports.first())
        assertEquals("No repositories were opted in at start.", reports.last().details)
    }

    @Test
    fun `no upgrades skips saving but still scans and evaluates opted in repositories`() {
        val operations = Operations().apply { upgrade = false }
        val executor = QueuedExecutor()
        val service = AutoProcessService(MemoryAutoRunStore(), AutoWorkflow(operations), executor)
        service.start("service-user")
        executor.runNext()
        assertFalse(operations.calls.any { it.startsWith("save:") })
        assertTrue(operations.calls.contains("plugins"))
        assertTrue(operations.calls.contains("node"))
        assertTrue(operations.calls.indexOf("refresh") < operations.calls.indexOf("pr:example/current"))
        assertEquals(AutoRunStatus.COMPLETED, service.snapshot().run?.status)
    }

    @Test
    fun `Auto drafts npm versions with the shared maturity policy saves roles and scans before repository writes`() {
        val operations =
            Operations().apply {
                stored =
                    stored.copy(
                        nodeDependencies = mutableMapOf("parent" to "1.0.0", "@scope/package" to "1.0.0"),
                        nodeTransientDependencies = setOf("parent"),
                    )
            }
        val executor = QueuedExecutor()
        val service = AutoProcessService(MemoryAutoRunStore(), AutoWorkflow(operations), executor)
        service.start("alice")
        executor.runNext()
        assertEquals(AutoRunStatus.COMPLETED, service.snapshot().run?.status)
        assertEquals(mapOf("parent" to "1.2.0", "@scope/package" to "1.2.0"), operations.stored.nodeDependencies)
        assertEquals(setOf("parent"), operations.stored.nodeTransientDependencies)
        assertTrue(operations.calls.containsAll(listOf("available:node:parent", "available:node:@scope/package")))
        assertTrue(operations.calls.indexOf("save:alice") < operations.calls.indexOf("node"))
        assertTrue(operations.calls.indexOf("node") < operations.calls.indexOf("refresh"))
        assertTrue(operations.calls.indexOf("node") < operations.calls.indexOf("pr:example/updated"))
        val draft = service.snapshot().logs.single { it.step == "Draft latest stable non-major versions" }
        assertTrue(draft.details!!.contains("npm:parent: 1.0.0 -> 1.2.0"))
        assertTrue(service.snapshot().logs.any { it.step == "Scan Node" })
    }

    @Test
    fun `Auto upgrades BOM only targets independently and saves before coverage scans and repository writes`() {
        val key = "example:bom"
        val operations =
            Operations().apply {
                stored =
                    stored.copy(
                        dependencies = mutableMapOf(),
                        platformBoms = mutableMapOf(key to "1.0"),
                        ignoredDependencies = setOf(key),
                    )
                onDependencies = { assertEquals("1.2", stored.platformBoms[key]) }
                onPullRequest = { assertEquals("1.2", stored.platformBoms[key]) }
            }
        val executor = QueuedExecutor()
        val service = AutoProcessService(MemoryAutoRunStore(), AutoWorkflow(operations), executor)
        service.start("alice")
        executor.runNext()
        assertEquals(AutoRunStatus.COMPLETED, service.snapshot().run?.status)
        assertEquals(mapOf(key to "1.2"), operations.stored.platformBoms)
        assertTrue(operations.stored.dependencies.isEmpty())
        assertEquals(mapOf("example.plugin" to "2.0"), operations.stored.plugins)
        assertEquals(
            listOf(
                "targets:alice",
                "available:platform_bom:$key",
                "save:alice",
                "dependencies",
                "boms",
                "plugins",
                "node",
                "refresh",
                "pr:example/current",
                "pr:example/updated",
            ),
            operations.calls,
        )
        val draft = service.snapshot().logs.single { it.step == "Draft latest stable non-major versions" }
        assertTrue(draft.details!!.contains("BOM:$key: 1.0 -> 1.2"))
    }

    @Test
    fun `auto skips young and undated releases and warns when missing dates change its selection`() {
        listOf(false, true).forEach { unknown ->
            val operations =
                Operations().apply {
                    stored.nodeDependencies["parent"] = "1.0.0"
                    stored.platformBoms["example:bom"] = "1.0"
                    upgradeYoung = !unknown
                    if (unknown) upgradeReleaseDate = null
                }
            val executor = QueuedExecutor()
            val service = AutoProcessService(MemoryAutoRunStore(), AutoWorkflow(operations), executor)
            service.start("alice")
            executor.runNext()
            assertFalse(operations.calls.any { it.startsWith("save:") })
            assertEquals("1.0", operations.stored.dependencies["example:library"])
            assertEquals("1.0.0", operations.stored.nodeDependencies["parent"])
            assertEquals("1.0", operations.stored.platformBoms["example:bom"])
            assertEquals(AutoRunStatus.COMPLETED, service.snapshot().run?.status)
            val report = service.snapshot().logs.single { it.step == "Draft latest stable non-major versions" }
            if (unknown) {
                assertTrue(report.message.contains("release-date warnings"))
                assertTrue(report.details!!.contains("Warning: example:library 1.2 skipped because its release date is unknown."))
                assertTrue(report.details!!.contains("Warning: BOM:example:bom 1.2 skipped because its release date is unknown."))
            } else {
                assertNull(report.details)
            }
        }
    }

    @Test
    fun `skipped repository reports clear the active step without adding a log entry`() {
        val store = MemoryAutoRunStore()
        val run = checkNotNull(store.tryStart("alice"))
        listOf(
            "No changes required; Create PR is disabled",
            "Skipped: repository is ignored by alice",
            "Skipped: Auto opt-in or GitHub App access was removed",
        ).forEach { message ->
            store.startStep(run.id, "Check repository and create PR", "example/current")
            store.report(run.id, AutoReport(message))
            assertEquals(1, store.snapshot().logs.size)
            assertNull(store.snapshot().run?.step)
            assertNull(store.snapshot().run?.repository)
            assertNull(store.snapshot().run?.stepStartedAt)
        }
    }

    @Test
    fun `repository failures and created PRs with unfinished cleanup remain in the log`() {
        listOf(
            AutoReport("Auto stopped: repository could not be scanned; work is unfinished", "example/updated"),
            AutoReport(
                "Pull request created, but superseded PR cleanup is unfinished",
                "Cleanup failed",
                "https://github.com/example/updated/pull/42",
            ),
        ).forEach { report ->
            val operations = Operations().apply { onPullRequest = { throw AutoStopped(report) } }
            val executor = QueuedExecutor()
            val service = AutoProcessService(MemoryAutoRunStore(), AutoWorkflow(operations), executor)
            service.start("alice")
            executor.runNext()
            val snapshot = service.snapshot()
            assertEquals(AutoRunStatus.STOPPED, snapshot.run?.status)
            assertEquals("example/current", snapshot.logs.last().repository)
            assertEquals(report.message, snapshot.logs.last().message)
            assertEquals(report.url, snapshot.logs.last().url)
        }
    }

    @Test
    fun `each unsafe scan or unsuccessful refresh stops all following stages and PR creation`() {
        listOf("dependencies", "boms", "plugins", "node", "refresh").forEach { stage ->
            val operations = Operations().apply { fail = stage }
            val executor = QueuedExecutor()
            val service = AutoProcessService(MemoryAutoRunStore(), AutoWorkflow(operations), executor)
            service.start("service-user")
            executor.runNext()
            assertEquals(AutoRunStatus.STOPPED, service.snapshot().run?.status)
            assertEquals(stage, operations.calls.last())
            assertFalse(operations.calls.any { it.startsWith("pr:") })
            assertTrue(
                service
                    .snapshot()
                    .logs
                    .last()
                    .message
                    .contains("unfinished"),
            )
            assertNotNull(service.start("bob"))
        }
    }

    @Test
    fun `worker errors interruptions and submission failures have terminal persisted outcomes`() {
        val operations = Operations().apply { onDependencies = { throw IOException("Synthetic failure") } }
        val executor = QueuedExecutor()
        val store = MemoryAutoRunStore()
        val service = AutoProcessService(store, AutoWorkflow(operations), executor)
        service.start("service-user")
        executor.runNext()
        assertEquals(AutoRunStatus.FAILED, store.snapshot().run?.status)
        assertTrue(
            store
                .snapshot()
                .logs
                .last()
                .details!!
                .contains("Synthetic failure"),
        )
        assertNull(store.snapshot().run?.step)
        store.healthy = false
        service.start("service-user")
        executor.runNext()
        assertEquals(AutoRunStatus.INTERRUPTED, store.snapshot().run?.status)
        store.healthy = true
        executor.shutdown()
        val handler = routes(*autoProcessRoutes(service, username = { "service-user" }).toTypedArray())
        assertEquals(Status.SERVICE_UNAVAILABLE, handler(Request(Method.GET, "/internal/triggerAuto")).status)
        assertEquals(AutoRunStatus.FAILED, store.snapshot().run?.status)
    }

    @Test
    fun `active step is observable while work runs and authenticated logs support pagination`() {
        val store = MemoryAutoRunStore()
        val operations = Operations()
        val executor = QueuedExecutor()
        val service = AutoProcessService(store, AutoWorkflow(operations), executor)
        operations.onDependencies = {
            assertEquals("Scan Dependencies", service.snapshot().run?.step)
            assertNotNull(service.snapshot().run?.stepStartedAt)
        }
        operations.onRefresh = {
            assertEquals("Refresh Dependency Scanner", service.snapshot().run?.step)
            assertNotNull(service.snapshot().run?.stepStartedAt)
            assertFalse(operations.calls.any { it.startsWith("pr:") })
        }
        service.start("alice")
        executor.runNext()
        val handler = routes(*autoProcessRoutes(service, username = { "bob" }).toTypedArray()).withUserCacheControl()
        val response = handler(Request(Method.GET, "/internal/api/auto/status"))
        assertEquals("no-store", response.header("Cache-Control"))
        val json = JsonParser.parseString(response.bodyString()).asJsonObject
        assertEquals("alice", json["run"].asJsonObject["username"].asString)
        val firstId =
            store
                .snapshot()
                .logs
                .last()
                .id
        val older = handler(Request(Method.GET, "/internal/api/auto/status?before=$firstId"))
        assertTrue(
            JsonParser
                .parseString(older.bodyString())
                .asJsonObject["logs"]
                .asJsonArray
                .all { it.asJsonObject["id"].asLong < firstId },
        )
        listOf("x", "0", "-1", "9223372036854775808").forEach {
            assertEquals(Status.BAD_REQUEST, handler(Request(Method.GET, "/internal/api/auto/status?before=$it")).status)
        }
        val secured = routes(*autoProcessRoutes(service).toTypedArray())
        assertThrows(RuntimeException::class.java) { secured(Request(Method.GET, "/internal/triggerAuto")) }
        assertThrows(RuntimeException::class.java) { secured(Request(Method.GET, "/internal/api/auto/status")) }
    }

    @Test
    fun `all logs and run metadata are returned and only older inactive runs can be deleted globally`() {
        val store = MemoryAutoRunStore()
        val previous = checkNotNull(store.tryStart("alice"))
        repeat(150) { store.report(previous.id, AutoReport("Previous report $it")) }
        store.finish(previous.id, AutoRunStatus.COMPLETED, AutoReport("Finished"))
        val latest = checkNotNull(store.tryStart("bob"))
        val snapshot = store.snapshot()
        assertEquals(153, snapshot.logs.size)
        assertNull(snapshot.nextBefore)
        assertTrue(snapshot.logs.any { it.runId == previous.id && it.message == "Auto process started" })
        val previousMetadata = snapshot.runs.single { it.id == previous.id }
        assertEquals(previous.startedAt, previousMetadata.startedAt)
        assertNotNull(previousMetadata.finishedAt)
        assertEquals(AutoRunStatus.COMPLETED, previousMetadata.status)
        val service = AutoProcessService(store, AutoWorkflow(Operations()), QueuedExecutor())
        val handler = routes(*autoProcessRoutes(service, username = { "another-user" }).toTypedArray()).withUserCacheControl()

        fun delete(id: String) = handler(Request(Method.DELETE, "/internal/api/auto/runs/$id"))
        assertEquals(Status.CONFLICT, delete(latest.id).status)
        store.finish(latest.id, AutoRunStatus.FAILED, AutoReport("Failed"))
        assertEquals(Status.CONFLICT, delete(latest.id).status)
        val deleted = delete(previous.id.uppercase())
        assertEquals(Status.NO_CONTENT, deleted.status)
        assertEquals("no-store", deleted.header("Cache-Control"))
        assertEquals(Status.NOT_FOUND, delete(previous.id).status)
        val recreated = AutoProcessService(store, AutoWorkflow(Operations()), QueuedExecutor())
        assertEquals(latest.id, recreated.snapshot().run?.id)
        assertTrue(recreated.snapshot().logs.all { it.runId == latest.id })
        assertEquals(listOf(latest.id), recreated.snapshot().runs.map { it.id })
        listOf("invalid", "1-1-1-1-1", "00000000-0000-0000-0000-00000000000x").forEach {
            assertEquals(Status.BAD_REQUEST, delete(it).status)
        }
        val secured = routes(*autoProcessRoutes(service).toTypedArray())
        assertThrows(RuntimeException::class.java) {
            secured(Request(Method.DELETE, "/internal/api/auto/runs/${latest.id}"))
        }
    }

    @Test
    fun `finishing any Auto outcome retains ten complete runs and their logs without pruning an active run`() {
        val store = MemoryAutoRunStore()
        val ids = mutableListOf<String>()
        val outcomes = AutoRunStatus.entries.filter { it != AutoRunStatus.RUNNING }
        repeat(15) { index ->
            val run = checkNotNull(store.tryStart("alice"))
            ids += run.id
            repeat(120) { store.report(run.id, AutoReport("Run $index report $it")) }
            if (index >= 10) {
                assertEquals(11, store.snapshot().runs.size)
                assertEquals(run.id, store.snapshot().run?.id)
                assertEquals(AutoRunStatus.RUNNING, store.snapshot().run?.status)
            }
            store.finish(run.id, outcomes[index % outcomes.size], AutoReport("Finished"))
            val snapshot = store.snapshot()
            val expected = ids.takeLast(10).toSet()
            assertEquals(expected, snapshot.runs.map { it.id }.toSet())
            assertEquals(expected, snapshot.logs.map { it.runId }.toSet())
            assertEquals(expected.size * 122, snapshot.logs.size)
            assertNull(snapshot.nextBefore)
            expected.forEach { id ->
                assertEquals(122, snapshot.logs.count { it.runId == id })
                assertEquals("Auto process started", snapshot.logs.first { it.runId == id }.message)
                assertEquals("Finished", snapshot.logs.last { it.runId == id }.message)
            }
        }
        assertEquals(AutoRunDeletion.NOT_FOUND, store.deleteRun(ids.first()))
        assertEquals(AutoRunDeletion.PROTECTED, store.deleteRun(ids.last()))
    }

    @Test
    fun `deleting history preserves remaining logs pagination and monotonic new log IDs`() {
        val store = MemoryAutoRunStore()
        val first = checkNotNull(store.tryStart("alice"))
        store.finish(first.id, AutoRunStatus.COMPLETED, AutoReport("First finished"))
        val second = checkNotNull(store.tryStart("alice"))
        store.finish(second.id, AutoRunStatus.COMPLETED, AutoReport("Second finished"))
        val cursor =
            store
                .snapshot()
                .logs
                .last()
                .id
        val third = checkNotNull(store.tryStart("bob"))
        store.finish(third.id, AutoRunStatus.COMPLETED, AutoReport("Third finished"))
        val largest =
            store
                .snapshot()
                .logs
                .last()
                .id
        assertEquals(AutoRunDeletion.DELETED, store.deleteRun(second.id))
        assertEquals(
            listOf(first.id),
            store
                .snapshot(cursor)
                .logs
                .map { it.runId }
                .distinct(),
        )
        val fourth = checkNotNull(store.tryStart("alice"))
        assertTrue(
            store
                .snapshot()
                .logs
                .last()
                .id > largest,
        )
        assertEquals(fourth.id, store.snapshot().run?.id)
    }

    @Test
    fun `latest stable non major selector matches bulk upgrade eligibility`() {
        fun candidate(
            version: String,
            prerelease: Boolean = false,
            major: Boolean = false,
            releaseDate: String? = "2024-01-01T00:00:00Z",
            young: Boolean = false,
        ) = AvailableVersion(version, prerelease, major, releaseDate = releaseDate, young = young)
        val versions =
            AvailableVersions(
                "example:library",
                "01.2",
                listOf(
                    candidate("1.8"),
                    candidate("2.0", major = true),
                    candidate("1.9-RC1", prerelease = true),
                    candidate("1.10", young = true),
                    candidate("1.9", releaseDate = null),
                    candidate("1.3"),
                    candidate("1.1"),
                ),
            )
        assertEquals("1.8", latestStableNonMajor(versions))
        assertEquals("1.9", latestStableNonMajor(versions, requireReleaseDate = false))
        assertNull(latestStableNonMajor(versions.copy(currentVersion = "latest.release")))
        assertNull(latestStableNonMajor(versions.copy(versions = listOf(candidate("2.0", major = true)))))
    }

    @Test
    fun `Node Auto selection uses semantic version precedence and ignores build metadata`() {
        val versions =
            AvailableVersions(
                "parent",
                "1.0.0+build.1",
                listOf(
                    AvailableVersion("1.0.0+build.2", false, false, "2024-01-01T00:00:00Z"),
                    AvailableVersion("1.10.0", false, false, "2024-01-01T00:00:00Z"),
                    AvailableVersion("1.9.0", false, false, "2024-01-01T00:00:00Z"),
                    AvailableVersion("1.11.0", false, false, "2024-01-01T00:00:00Z", young = true),
                    AvailableVersion("1.12.0", false, false),
                    AvailableVersion("1.13.0-beta.1", true, false, "2024-01-01T00:00:00Z"),
                    AvailableVersion("2.0.0", false, true, "2024-01-01T00:00:00Z"),
                ),
            )
        assertEquals("1.10.0", latestStableNonMajor(versions, kind = "node"))
        assertEquals("1.12.0", latestStableNonMajor(versions, requireReleaseDate = false, kind = "node"))
        assertNull(latestStableNonMajor(versions.copy(versions = versions.versions.take(1)), kind = "node"))
    }
}
