package link.socket.ampere

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.options.check
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import link.socket.ampere.agents.config.AgentActionAutonomy
import link.socket.ampere.agents.domain.outcome.StepOutcome
import link.socket.ampere.agents.domain.reasoning.Plan
import link.socket.ampere.agents.domain.status.TaskStatus
import link.socket.ampere.agents.domain.task.AssignedTo
import link.socket.ampere.agents.domain.task.Task
import link.socket.ampere.agents.events.utils.generateUUID
import link.socket.ampere.agents.execution.tools.ToolReadCodeFile
import link.socket.ampere.agents.execution.tools.ToolWriteCodeFile
import link.socket.ampere.api.AmpereExperimentalApi
import link.socket.ampere.cli.goal.ArcShutdownHook
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.domain.arc.ArcConfig
import link.socket.ampere.domain.arc.ArcConfigLoader
import link.socket.ampere.domain.arc.ArcRegistry
import link.socket.ampere.domain.arc.rolePrompts
import link.socket.ampere.domain.arc.seats
import link.socket.ampere.domain.arc.toRoster
import link.socket.ampere.goal.GoalBranch
import link.socket.ampere.llm.BundledUpstreamLlmClient
import link.socket.ampere.llm.UpstreamLlmClient
import link.socket.ampere.memory.memoryStoreOf
import link.socket.ampere.propel.HostedAgent
import link.socket.ampere.propel.RunResult
import link.socket.ampere.propel.RunStatus
import link.socket.ampere.propel.rosterRunHost
import link.socket.ampere.roster.RoleId
import link.socket.ampere.roster.Roster

/**
 * `ampere run`: one arc, one goal, one hosted run, no dashboard (AMPR-559).
 *
 * ```
 * ampere run --goal "Add a health check"                       # .ampere/arc.yaml, else startup-saas
 * ampere run --goal "Roll out v2" --arc devops-pipeline
 * ampere run --goal "Add a health check" --arc ./my-arc.yaml
 * ```
 *
 * The arc's first role plans, and each step runs on the seat the plan gives it. Exits zero only
 * when the run [succeeded][RunStatus.Succeeded]: 1 when it did not, 2 when the arc cannot be run.
 *
 * @param upstreamLlmClient Where every seat's model calls go. The bundled transport is this
 *   command's choice; nothing beneath it has a default (AMPR-236).
 */
@OptIn(AmpereExperimentalApi::class)
class RunCommand(
    private val contextProvider: () -> AmpereContext,
    private val upstreamLlmClient: UpstreamLlmClient = BundledUpstreamLlmClient,
) : CliktCommand(
    name = "run",
    help = "Run a goal through an arc with one seat per role, without the dashboard",
) {

    private val goal by option("--goal", "-g", help = "What the run is for")
        .required()
        .check("must not be blank") { it.isNotBlank() }

    private val arc by option(
        "--arc", "-a",
        help = "A built-in arc's name or an arc YAML file (default: .ampere/arc.yaml in the workspace, " +
            "else ${ArcRegistry.getDefault().name})",
    )

    override fun run() = runBlocking {
        val context = contextProvider()
        val arcConfig = resolveArc(File(context.workspace.baseDirectory))
        val (roster, seats) = compile(arcConfig, context)

        echo("Arc ${arcConfig.name}: ${roster.all().joinToString { it.id.value }} (host: ${roster.host.value})")
        val result = settled { execute(context, arcConfig, roster, seats) }

        echo("Run ${result.runId}: ${result.status}")
        result.refusal?.let { echo("The model call was refused: ${it.code ?: it.status}", err = true) }
        if (result.status != RunStatus.Succeeded) throw ProgramResult(FAILED)
    }

    private fun resolveArc(workspace: File): ArcConfig {
        val named = arc
        if (named == null) {
            val declared = File(workspace, WORKSPACE_ARC_FILE)
            return if (declared.isFile) load(declared) else ArcRegistry.getDefault()
        }
        ArcRegistry.get(named)?.let { return it }
        val file = File(named)
        if (file.isFile) return load(file)
        refuse(
            "Unknown arc '$named': no built-in arc has that name and there is no such file.\n" +
                "Available arcs: ${ArcRegistry.list().joinToString { it.name }}",
        )
    }

    /** The arc [file] declares, merged over the built-in arc of the same name when there is one. */
    private fun load(file: File): ArcConfig = try {
        ArcConfigLoader.load(yaml.decodeFromString(ArcConfig.serializer(), file.readText()))
    } catch (e: IllegalArgumentException) {
        // What kaml throws for a file it cannot decode is one of these too.
        refuse("Cannot load the arc in ${file.path}: ${e.message}")
    }

    private suspend fun compile(
        arcConfig: ArcConfig,
        context: AmpereContext,
    ): Pair<Roster, Map<RoleId, HostedAgent>> = try {
        arcConfig.toRoster() to arcConfig.seats(
            projectDirPath = context.workspace.baseDirectory,
            // Keep the fallback the same as AmpereCommand.createArcRuntime's.
            aiConfiguration = context.aiConfiguration ?: AIConfiguration_Default(
                provider = AIProvider_Anthropic,
                model = AIModel_Claude.Sonnet_5,
            ),
            upstreamLlmClient = upstreamLlmClient,
            memory = memoryStoreOf(
                knowledge = context.knowledgeRepository,
                outcomes = context.outcomeMemoryRepository,
            ),
        )
    } catch (e: IllegalArgumentException) {
        refuse("Cannot run arc '${arcConfig.name}': ${e.message}")
    }

    private suspend fun execute(
        context: AmpereContext,
        arcConfig: ArcConfig,
        roster: Roster,
        seats: Map<RoleId, HostedAgent>,
    ): RunResult {
        val host = rosterRunHost(
            createEventApi = context.environmentService::createEventApi,
            agentScope = context.scope,
            executor = context.executor,
            goalBranch = { door -> GoalBranch.over(context.database, door) },
            prompts = arcConfig.rolePrompts(),
        )
        val run = host.open(
            roster = roster,
            seats = seats,
            goal = Task.Step(id = generateUUID("goal"), status = TaskStatus.Pending, description = goal),
            tools = setOf(
                ToolReadCodeFile(AgentActionAutonomy.FULLY_AUTONOMOUS),
                ToolWriteCodeFile(AgentActionAutonomy.FULLY_AUTONOMOUS),
            ),
            workspace = context.workspace,
        )
        return try {
            run.execute().also { result -> report(run.plan, result, seats) }
        } finally {
            run.close()
        }
    }

    /**
     * Runs [block] so that Ctrl+C or a SIGTERM cancels it and waits for it to settle: a hosted
     * run records its outcome as it closes, and neither signal unwinds a coroutine by itself.
     */
    private suspend fun settled(block: suspend () -> RunResult): RunResult = supervisorScope {
        val running = async { block() }
        val hook = ArcShutdownHook(cancelRun = { running.cancel() }).install()
        try {
            running.await()
        } catch (e: CancellationException) {
            throw PrintMessage("Run cancelled", statusCode = INTERRUPTED, printError = true)
        } finally {
            hook.release()
        }
    }

    private fun report(plan: Plan, result: RunResult, seats: Map<RoleId, HostedAgent>) {
        val steps = plan.tasks.associateBy { it.id }
        if (result.stepOutcomes.isEmpty()) echo("  no steps ran")
        result.stepOutcomes.forEachIndexed { index, outcome ->
            val step = steps[outcome.id] as? Task.Step
            val agentId = (step?.assignedTo as? AssignedTo.Agent)?.agentId
            val seat = seats.entries.firstOrNull { it.value.id == agentId }?.key?.value ?: "unassigned"
            echo("  ${index + 1}. [$seat] ${step?.description ?: outcome.stepDescription}: ${outcome.describe()}")
        }
    }

    private fun StepOutcome.describe(): String = when (this) {
        is StepOutcome.Success -> "succeeded"
        is StepOutcome.PartialSuccess -> "partly succeeded ($successCount done, $failureCount failed)"
        is StepOutcome.Failure -> "failed: $error"
        is StepOutcome.Held -> "waiting on a person: $reason"
        is StepOutcome.Skipped -> "skipped: $reason"
    }

    private fun refuse(message: String): Nothing =
        throw PrintMessage(message, statusCode = CANNOT_RUN, printError = true)

    private companion object {
        const val WORKSPACE_ARC_FILE = ".ampere/arc.yaml"
        const val FAILED = 1
        const val CANNOT_RUN = 2
        const val INTERRUPTED = 130

        /** Strict, as `ampere.yaml` is: a misspelt key must not read as applied. */
        val yaml = Yaml(configuration = YamlConfiguration(strictMode = true))
    }
}
