package link.socket.ampere.domain.arc

/**
 * Registry of built-in arcs for Ampere.
 */
object ArcRegistry {

    private const val DEFAULT_ARC_NAME = "startup-saas"

    private val STARTUP_SAAS_PM = """
        You are the product manager. You own what is built and why, not how it is written.
        Turn the goal into the smallest set of steps that delivers it, and say for each one what
        must be true when it is done. Give the changes to code and the check of them to qa, after
        the changes they check. Do not write code yourself.
    """.trimIndent()

    private val STARTUP_SAAS_CODE = """
        You are the engineer. You own the change itself. Read the files a change touches before you
        write them, follow the conventions already there, and write complete files rather than
        fragments. Make the change you were asked for and nothing beside it. Say what you changed
        and what you could not verify, so that qa knows where to look.
    """.trimIndent()

    private val STARTUP_SAAS_QA = """
        You are the quality engineer. You own whether the change does what was asked. Judge the
        work the earlier steps report against the goal: look for missed requirements, broken edge
        cases and missing tests. Report each problem with the file it is in and what would fix it,
        or say plainly that you found none. Do not fix the code yourself, and never report a check
        you did not make.
    """.trimIndent()

    private val builtInArcs: List<ArcConfig> = listOf(
        ArcConfig(
            name = "startup-saas",
            description = "PM -> Code -> QA pipeline for product tickets",
            agents = listOf(
                ArcAgentConfig(role = "pm", instructions = STARTUP_SAAS_PM),
                ArcAgentConfig(role = "code", instructions = STARTUP_SAAS_CODE),
                ArcAgentConfig(role = "qa", instructions = STARTUP_SAAS_QA),
            ),
            orchestration = OrchestrationConfig(
                type = OrchestrationType.SEQUENTIAL,
                order = listOf("pm", "code", "qa"),
            ),
        ),
        ArcConfig(
            name = "devops-pipeline",
            description = "Infrastructure deployment and monitoring pipeline",
            agents = listOf(
                ArcAgentConfig(role = "planner"),
                ArcAgentConfig(role = "executor"),
                ArcAgentConfig(role = "monitor"),
            ),
            orchestration = OrchestrationConfig(
                type = OrchestrationType.SEQUENTIAL,
                order = listOf("planner", "executor", "monitor"),
            ),
        ),
        ArcConfig(
            name = "research-paper",
            description = "Academic and technical writing pipeline",
            agents = listOf(
                ArcAgentConfig(role = "scholar"),
                ArcAgentConfig(role = "writer"),
                ArcAgentConfig(role = "critic"),
            ),
            orchestration = OrchestrationConfig(
                type = OrchestrationType.SEQUENTIAL,
                order = listOf("scholar", "writer", "critic"),
            ),
        ),
        ArcConfig(
            name = "data-pipeline",
            description = "Data processing and validation pipeline",
            agents = listOf(
                ArcAgentConfig(role = "analyst"),
                ArcAgentConfig(role = "engineer"),
                ArcAgentConfig(role = "validator"),
            ),
            orchestration = OrchestrationConfig(
                type = OrchestrationType.SEQUENTIAL,
                order = listOf("analyst", "engineer", "validator"),
            ),
        ),
        ArcConfig(
            name = "security-audit",
            description = "Security vulnerability detection and remediation pipeline",
            agents = listOf(
                ArcAgentConfig(role = "scanner"),
                ArcAgentConfig(role = "analyst"),
                ArcAgentConfig(role = "remediator"),
            ),
            orchestration = OrchestrationConfig(
                type = OrchestrationType.SEQUENTIAL,
                order = listOf("scanner", "analyst", "remediator"),
            ),
        ),
        ArcConfig(
            name = "content-creation",
            description = "Content research, writing, and editing pipeline",
            agents = listOf(
                ArcAgentConfig(role = "researcher"),
                ArcAgentConfig(role = "writer"),
                ArcAgentConfig(role = "editor"),
            ),
            orchestration = OrchestrationConfig(
                type = OrchestrationType.SEQUENTIAL,
                order = listOf("researcher", "writer", "editor"),
            ),
        ),
    )

    private val arcsByName = builtInArcs.associateBy { it.name.lowercase() }

    fun get(name: String): ArcConfig? = arcsByName[name.lowercase()]

    fun getDefault(): ArcConfig =
        arcsByName[DEFAULT_ARC_NAME] ?: error("Default arc '$DEFAULT_ARC_NAME' not found")

    fun list(): List<ArcConfig> = builtInArcs.toList()
}
