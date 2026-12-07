package no.nav.platforce.tool

import mu.KotlinLogging
import no.nav.platforce.tool.auto.AutoProcessService
import no.nav.platforce.tool.auto.AutoWorkflow
import no.nav.platforce.tool.auto.DatabaseAutoRunStore
import no.nav.platforce.tool.auto.DefaultAutoOperations
import no.nav.platforce.tool.auto.SlackAutoReporter
import no.nav.platforce.tool.auto.autoProcessRoutes
import no.nav.platforce.tool.auto.autoRepositoriesRoutes
import no.nav.platforce.tool.config.env
import no.nav.platforce.tool.config.env_NAIS_CLUSTER_NAME
import no.nav.platforce.tool.config.secret_PLATFORCE_TOOLING_APP_ID
import no.nav.platforce.tool.config.secret_PLATFORCE_TOOLING_PRIVATE_KEY
import no.nav.platforce.tool.db.PostgresDatabase
import no.nav.platforce.tool.github.DefaultGithubAccessTokenHandler
import no.nav.platforce.tool.github.DefaultGithubClient
import no.nav.platforce.tool.github.GithubAppAuthenticator
import no.nav.platforce.tool.github.parsePrivateKey
import no.nav.platforce.tool.ignore.ignoredRepositoriesRoutes
import no.nav.platforce.tool.internal.databaseAdminRoutes
import no.nav.platforce.tool.internal.internalRoutes
import no.nav.platforce.tool.nais.NaisConsoleClient
import no.nav.platforce.tool.nais.deploymentRefreshRoutes
import no.nav.platforce.tool.nais.deploymentsRoutes
import no.nav.platforce.tool.node.NodeSecurityScanner
import no.nav.platforce.tool.node.NodeSecurityService
import no.nav.platforce.tool.node.NodeTargetResolver
import no.nav.platforce.tool.node.nodeSecurityRoutes
import no.nav.platforce.tool.notes.ignoredNotesRoutes
import no.nav.platforce.tool.notes.repositoryNotesRoutes
import no.nav.platforce.tool.pullrequests.DependencyPullRequestService
import no.nav.platforce.tool.repositories.DependencyScanCache
import no.nav.platforce.tool.repositories.DependencyScanViewService
import no.nav.platforce.tool.repositories.DependencyScanner
import no.nav.platforce.tool.repositories.RepositoryViewService
import no.nav.platforce.tool.repositories.dependencyScanRoutes
import no.nav.platforce.tool.repositories.repositoryViewRoutes
import no.nav.platforce.tool.resolution.GradleTargetResolutionScanner
import no.nav.platforce.tool.resolution.GradleTargetResolutionService
import no.nav.platforce.tool.resolution.ResolutionDebugFiles
import no.nav.platforce.tool.resolution.targetResolutionRoutes
import no.nav.platforce.tool.security.OsvVulnerabilityService
import no.nav.platforce.tool.security.PluginSecurityScanner
import no.nav.platforce.tool.security.PluginSecurityService
import no.nav.platforce.tool.security.TargetSecurityScanner
import no.nav.platforce.tool.security.TargetSecurityService
import no.nav.platforce.tool.security.pluginSecurityRoutes
import no.nav.platforce.tool.security.targetSecurityRoutes
import no.nav.platforce.tool.targets.AvailableVersionsService
import no.nav.platforce.tool.targets.TargetVersionsUpdater
import no.nav.platforce.tool.targets.UpgradeSecurityScanner
import no.nav.platforce.tool.targets.availableVersionsRoutes
import no.nav.platforce.tool.targets.targetVersionsRoutes
import no.nav.platforce.tool.targets.upgradeSecurityRoutes
import no.nav.platforce.tool.user.selectedTeamRoutes
import no.nav.platforce.tool.user.withUserCacheControl
import no.nav.platforce.tool.workflowstats.DatabaseWorkflowStatsStore
import no.nav.platforce.tool.workflowstats.GithubWorkflowRunsClient
import no.nav.platforce.tool.workflowstats.WorkflowStatsService
import no.nav.platforce.tool.workflowstats.deployedRepositories
import no.nav.platforce.tool.workflowstats.workflowStatsRoutes
import okhttp3.OkHttpClient
import org.http4k.core.HttpHandler
import org.http4k.core.Method
import org.http4k.routing.ResourceLoader
import org.http4k.routing.bind
import org.http4k.routing.routes
import org.http4k.routing.static
import org.http4k.server.Http4kServer
import org.http4k.server.Netty
import org.http4k.server.asServer
import java.io.File
import java.nio.file.Path

class Application {
    private val workflowStatsStore = DatabaseWorkflowStatsStore()

    init {
        PostgresDatabase.createIgnoredDependenciesTable()
        PostgresDatabase.createIgnoredNotesTable()
        PostgresDatabase.createDeploymentRefreshMarkerTable()
        PostgresDatabase.createAutoRepositoriesTable()
        PostgresDatabase.createAutoProcessTables()
        workflowStatsStore.createTables()
    }

    private val log = KotlinLogging.logger { }

    private val local: Boolean = System.getenv(env_NAIS_CLUSTER_NAME) == null

    private val cluster = if (local) "local" else env(env_NAIS_CLUSTER_NAME)

    private val httpClient: OkHttpClient = OkHttpClient.Builder().build()

    private val githubAuthenticator =
        GithubAppAuthenticator(
            appId = env(secret_PLATFORCE_TOOLING_APP_ID),
            privateKey = parsePrivateKey(env(secret_PLATFORCE_TOOLING_PRIVATE_KEY)),
            httpClient = httpClient,
        )

    private val githubTokenHandler =
        DefaultGithubAccessTokenHandler(
            authenticator = githubAuthenticator,
            httpClient = httpClient,
        )

    private val githubClient =
        DefaultGithubClient(
            tokenHandler = githubTokenHandler,
            httpClient = httpClient,
        )

    private val dependencyScanCache = DependencyScanCache()

    private val resolutionDebugFiles = ResolutionDebugFiles()

    private val gradleTargetResolutionService = GradleTargetResolutionService(debugFiles = resolutionDebugFiles)

    private val gradleTargetResolutionScanner =
        GradleTargetResolutionScanner(
            gradleTargetResolutionService::resolve,
            coverageResolve = gradleTargetResolutionService::resolveCoverage,
            progress = { username, state, includeBoms ->
                gradleTargetResolutionService.progress(
                    username,
                    state,
                    if (includeBoms) ResolutionDebugFiles.Mode.BOM else ResolutionDebugFiles.Mode.NORMAL,
                )
            },
        )

    private val osvVulnerabilityService = OsvVulnerabilityService(httpClient)
    private val availableVersionsService = AvailableVersionsService(httpClient)
    private val nodeTargetResolver = NodeTargetResolver(debugFiles = resolutionDebugFiles)
    private val nodeSecurityService =
        NodeSecurityService(
            nodeTargetResolver,
            OsvVulnerabilityService(httpClient, ecosystem = "npm"),
        )
    private val upgradeSecurityScanner =
        UpgradeSecurityScanner(
            availableVersionsService,
            GradleTargetResolutionService(debugFiles = ResolutionDebugFiles(Path.of("/tmp/files/upgrade-scans")))::resolveUpgradeCandidates,
            osvVulnerabilityService,
            nodeSecurity = nodeSecurityService,
        )

    private val targetSecurityService = TargetSecurityService(osvVulnerabilityService)

    private val targetSecurityScanner = TargetSecurityScanner(targetSecurityService, gradleTargetResolutionScanner)
    private val pluginSecurityScanner =
        PluginSecurityScanner(
            gradleTargetResolutionService::resolvePlugins,
            PluginSecurityService(osvVulnerabilityService),
            progress = { username, state ->
                gradleTargetResolutionService.progress(username, state, ResolutionDebugFiles.Mode.PLUGINS)
            },
        )
    private val nodeSecurityScanner =
        NodeSecurityScanner(
            nodeSecurityService,
        )

    private val dependencyScanner =
        DependencyScanner(
            githubClient,
            includeNodeDevDependencies =
                System.getenv("PLATFORCE_NODE_INCLUDE_DEV_DEPENDENCIES")?.toBooleanStrict() ?: true,
        )

    private val dependencyScanViewService =
        DependencyScanViewService(dependencyScanCache, targetSecurityScanner, dependencyScanner, nodeSecurityScanner)

    private val pullRequestService = DependencyPullRequestService(githubClient, dependencyScanViewService)

    private val autoReporter =
        System
            .getenv("WEBHOOK_REPORTS")
            ?.let { webhook ->
                SlackAutoReporter(
                    httpClient,
                    webhook,
                    when {
                        local -> "http://localhost:8080/internal/gui/"
                        cluster.startsWith("dev-") -> "https://platforce-tool.intern.dev.nav.no/internal/gui/"
                        else -> "https://platforce-tool.intern.nav.no/internal/gui/"
                    },
                )
            }.also {
                if (it == null) log.warn { "WEBHOOK_REPORTS is not configured; Auto Slack reports are disabled" }
            }

    private val autoProcess =
        AutoProcessService(
            DatabaseAutoRunStore(),
            AutoWorkflow(
                DefaultAutoOperations(
                    availableVersionsService,
                    TargetVersionsUpdater(
                        gradleTargetResolutionScanner,
                        targetSecurityScanner,
                        pluginSecurityScanner,
                        upgradeSecurityScanner,
                        nodeSecurityScanner,
                    ),
                    targetSecurityScanner,
                    gradleTargetResolutionScanner,
                    pluginSecurityScanner,
                    githubClient,
                    dependencyScanner,
                    dependencyScanCache,
                    dependencyScanViewService,
                    pullRequestService,
                    nodeSecurityScanner,
                ),
            ),
            notify = { autoReporter?.report(it) },
        )

    fun apiServer(port: Int): Http4kServer = api().asServer(Netty(port))

    private val naisClient = NaisConsoleClient(httpClient)
    private val repositoryViewService = RepositoryViewService()

    private val workflowStatsService =
        WorkflowStatsService(
            GithubWorkflowRunsClient(githubTokenHandler, httpClient),
            workflowStatsStore,
            repositories = {
                deployedRepositories(
                    users = PostgresDatabase::getUniqueUsers,
                    deployments = naisClient::getRunningDeployments,
                    accessible = githubClient::listRepositories,
                    ignored = PostgresDatabase::getIgnoredRepositories,
                )
            },
        )

    fun api(): HttpHandler =
        routes(
            *internalRoutes(resolutionDebugFiles).toTypedArray(),
            *databaseAdminRoutes().toTypedArray(),
            *targetResolutionRoutes(gradleTargetResolutionScanner).toTypedArray(),
            *targetSecurityRoutes(targetSecurityScanner).toTypedArray(),
            *pluginSecurityRoutes(pluginSecurityScanner).toTypedArray(),
            *nodeSecurityRoutes(nodeSecurityScanner).toTypedArray(),
            *availableVersionsRoutes(availableVersionsService).toTypedArray(),
            *upgradeSecurityRoutes(upgradeSecurityScanner).toTypedArray(),
            "/internal/gui" bind Method.GET to static(ResourceLoader.Classpath("gui")),
            *selectedTeamRoutes().toTypedArray(),
            *dependencyScanRoutes(dependencyScanCache, dependencyScanner, pullRequestService, dependencyScanViewService).toTypedArray(),
            *targetVersionsRoutes(
                gradleTargetResolutionScanner,
                targetSecurityScanner,
                pluginSecurityScanner,
                upgradeSecurityScanner,
                nodeSecurityScanner,
            ).toTypedArray(),
            *repositoryNotesRoutes().toTypedArray(),
            *ignoredNotesRoutes().toTypedArray(),
            *autoRepositoriesRoutes(githubClient::listRepositories).toTypedArray(),
            *autoProcessRoutes(autoProcess).toTypedArray(),
            *ignoredRepositoriesRoutes().toTypedArray(),
            *deploymentsRoutes(naisClient, githubClient).toTypedArray(),
            *deploymentRefreshRoutes().toTypedArray(),
            *repositoryViewRoutes(naisClient, githubClient, dependencyScanViewService, repositoryViewService).toTypedArray(),
            *workflowStatsRoutes(workflowStatsService).toTypedArray(),
        ).withUserCacheControl()

    fun start() {
        log.info { "Starting in cluster $cluster" }
        val dir = File("/tmp/files")
        dir.mkdirs()
        apiServer(8080).start()
        workflowStatsService.startScheduler()
    }
}
