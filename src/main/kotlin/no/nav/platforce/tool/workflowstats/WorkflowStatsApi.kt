package no.nav.platforce.tool.workflowstats

import com.google.gson.Gson
import mu.KotlinLogging
import no.nav.platforce.tool.nais.RunningDeployments
import no.nav.platforce.tool.nais.availableRepositories
import no.nav.platforce.tool.user.extractPreferredUsername
import org.http4k.core.Method
import org.http4k.core.Request
import org.http4k.core.Response
import org.http4k.core.Status
import org.http4k.routing.bind
import java.sql.SQLException

fun workflowStatsRoutes(
    service: WorkflowStatsService,
    username: (Request) -> String = { extractPreferredUsername(it.header("Authorization")) },
) = listOf(
    "/internal/api/workflow-stats" bind Method.GET to { request ->
        username(request)
        val days = request.query("days")?.toIntOrNull() ?: 14
        if (days !in 1..90) {
            Response(Status.BAD_REQUEST).body("Expected days between 1 and 90")
        } else {
            try {
                json(Status.OK, service.stats(days))
            } catch (failure: SQLException) {
                KotlinLogging.logger { }.warn(failure) { "Could not read workflow stats" }
                json(Status.INTERNAL_SERVER_ERROR, mapOf("error" to "Could not read workflow stats"))
            }
        }
    },
    "/internal/api/workflow-stats/collect" bind Method.POST to { request ->
        username(request)
        if (service.collect()) {
            json(Status.ACCEPTED, service.status())
        } else {
            json(Status.CONFLICT, mapOf("error" to "Workflow stats collection is already running"))
        }
    },
)

private fun json(
    status: Status,
    body: Any,
) = Response(status).header("Content-Type", "application/json").body(Gson().toJson(body))

internal fun deployedRepositories(
    users: () -> List<String>,
    deployments: (String) -> RunningDeployments,
    accessible: () -> List<String>,
    ignored: (String) -> Collection<String>,
): Set<String> {
    val accessibleRepositories = accessible().toSet()
    return users()
        .flatMap { user ->
            try {
                deployments(user)
                    .availableRepositories(accessibleRepositories, ignored(user).toSet())
                    .applications
                    .mapNotNull { it.repository }
            } catch (failure: Exception) {
                KotlinLogging.logger { }.warn(failure) { "Could not load deployments for workflow stats user" }
                emptyList()
            }
        }.toSet()
}
