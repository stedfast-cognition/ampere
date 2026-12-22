package link.socket.ampere.agents.domain.cognition

import kotlinx.serialization.Serializable
import link.socket.ampere.agents.domain.cognition.sparks.CognitivePhase

/**
 * The SparkStack manages the accumulation of Spark layers and computes the
 * effective cognitive context.
 *
 * Think of it as a call stack for cognition: each Spark is a frame that adds
 * context and potentially narrows capabilities. The SparkStack never expands
 * capabilities—it can only narrow them. This is an architectural invariant that
 * ensures child contexts can never exceed parent permissions.
 *
 * Key behaviors:
 * - **Immutable push/pop**: Operations return new stacks rather than mutating
 *   in place, enabling safe concurrency and easy undo
 * - **Prompt composition**: The system prompt is built by concatenating
 *   affinity + all Spark contributions, what lasts the run first
 * - **Capability narrowing**: Tool access is the intersection of all Spark
 *   constraints; file access uses intersection for read/write and union for
 *   forbidden patterns
 *
 * @property affinity The foundational cognitive type, set at creation
 * @property sparks The list of Sparks on the stack, in order of application
 */
@Serializable
class SparkStack private constructor(
    val affinity: CognitiveAffinity,
    val sparks: List<Spark>,
) {
    /**
     * The number of Sparks currently on the stack.
     */
    val depth: Int get() = sparks.size

    /**
     * Creates a new SparkStack with the given Spark pushed onto it.
     *
     * This operation is immutable—the original stack is not modified.
     *
     * @param spark The Spark to push
     * @return A new SparkStack with the Spark added
     */
    fun push(spark: Spark): SparkStack = SparkStack(
        affinity = affinity,
        sparks = sparks + spark,
    )

    /**
     * Creates a new SparkStack with the top Spark removed.
     *
     * This operation is immutable—the original stack is not modified.
     *
     * @return A new SparkStack with the top Spark removed, or null if empty
     */
    fun pop(): SparkStack? {
        if (sparks.isEmpty()) return null
        return SparkStack(
            affinity = affinity,
            sparks = sparks.dropLast(1),
        )
    }

    /**
     * Returns the top Spark on the stack, or null if empty.
     */
    fun peek(): Spark? = sparks.lastOrNull()

    /**
     * Builds the complete system prompt from the affinity and all Spark contributions.
     *
     * What lasts the run is rendered ahead of what changes under it (AMPR-524), because a
     * provider caches a prompt only up to the first byte that differs from an earlier one:
     *
     * 1. The caller's [preamble], when one is given
     * 2. Affinity header, the role label of the sparks that last the run, and the affinity's
     *    prompt fragment
     * 3. The [Spark.promptContribution] of every [SparkLifetime.RUN] spark, in stack order
     * 4. The caller's [recalledContext], when one is given
     * 5. The [Spark.phaseContributions] entry for [currentPhase] of each of those same sparks,
     *    in stack order, under a `### When <Phase> (<spark name>)` heading: the section no
     *    longer sits beside the spark it belongs to, so the heading says whose it is
     * 6. The sparks that belong to the call, [SparkLifetime.TASK] and then
     *    [SparkLifetime.PHASE], each with its own role label, contribution and phase section
     *
     * Everything up to and including 3 is the same bytes whatever [currentPhase],
     * [recalledContext] and per-call sparks are; [renderSystemPrompt] returns the same prompt
     * with that boundary marked. A `---` separates the parts, and a part with nothing to say
     * writes neither text nor rule.
     *
     * Brute-force composition — every spark on the stack contributes; nothing is dropped or
     * overridden. Within one of the groups above, later sparks appear later in the prompt.
     *
     * @param currentPhase Optional cognitive phase. When non-null, each spark's per-phase
     *   contribution for that phase is included. When null, only base contributions are.
     * @param preamble Optional caller-owned text rendered trimmed, ahead of everything the
     *   stack contributes, followed by a `---` separator. This is the slot for a consumer's
     *   own charter: a host that must speak first does not have to concatenate around the
     *   cognitive-context header, and so cannot get the separators wrong. Null or blank
     *   leaves the prompt byte-for-byte what it would be without the parameter.
     * @param recalledContext Optional caller-owned text rendered trimmed. The slot for what
     *   RECALL found (AMPR-394): a fact about *this* piece of work rather than part of who
     *   the agent is, so it is kept apart from the sparks and rendered behind the ones that
     *   last the run. Null or blank leaves the prompt byte-for-byte what it would be without
     *   the parameter.
     * @return The complete system prompt as markdown
     */
    fun buildSystemPrompt(
        currentPhase: CognitivePhase? = null,
        preamble: String? = null,
        recalledContext: String? = null,
    ): String = renderSystemPrompt(
        currentPhase = currentPhase,
        preamble = preamble,
        recalledContext = recalledContext,
    ).text

    /**
     * [buildSystemPrompt]'s prompt in two parts (AMPR-525): [SystemPrompt.stable] is its parts
     * 1 to 3, [SystemPrompt.changing] everything behind them, and [SystemPrompt.text] exactly
     * what [buildSystemPrompt] returns for the same arguments.
     *
     * [SystemPrompt.stable] is the same bytes for every [currentPhase], [recalledContext] and
     * set of [SparkLifetime.TASK] and [SparkLifetime.PHASE] sparks. It moves when the affinity,
     * the [preamble] or the [SparkLifetime.RUN] sparks do.
     *
     * @param currentPhase As [buildSystemPrompt].
     * @param preamble As [buildSystemPrompt].
     * @param recalledContext As [buildSystemPrompt].
     */
    fun renderSystemPrompt(
        currentPhase: CognitivePhase? = null,
        preamble: String? = null,
        recalledContext: String? = null,
    ): SystemPrompt {
        val (runSparks, callSparks) = sparks.partition { it.lifetime == SparkLifetime.RUN }
        return SystemPrompt(
            stable = renderStablePart(runSparks, preamble),
            changing = renderChangingPart(runSparks, callSparks, currentPhase, recalledContext),
        )
    }

    /** Takes no phase, recall or per-call spark, so nothing that changes can reach it. */
    private fun renderStablePart(runSparks: List<Spark>, preamble: String?): String = buildString {
        if (!preamble.isNullOrBlank()) {
            appendLine(preamble.trim())
            appendLine()
            appendLine("---")
            appendLine()
        }

        // Start with affinity
        appendLine("# Cognitive Context")
        appendLine()
        appendLine("**Affinity:** ${affinity.name}")

        // Only the run's sparks: a phase spark's role fragment up here would change the
        // header, and so everything behind it, at every phase.
        val runRole = roleLabel(runSparks)
        if (runRole != null) {
            appendLine("**Role:** $runRole")
        }
        appendLine()
        appendLine(affinity.promptFragment)

        for (spark in runSparks) {
            appendPart(spark.promptContribution)
        }
    }

    private fun renderChangingPart(
        runSparks: List<Spark>,
        callSparks: List<Spark>,
        currentPhase: CognitivePhase?,
        recalledContext: String?,
    ): String = buildString {
        appendPart(recalledContext?.trim())

        if (currentPhase != null) {
            for (spark in runSparks) {
                appendPart(spark.phaseSection(currentPhase, heading = "${phaseHeading(currentPhase)} (${spark.name})"))
            }
        }

        // Stable sort: stack order holds among sparks of one lifetime.
        for (spark in callSparks.sortedBy { it.lifetime }) {
            appendPart(
                listOfNotNull(
                    roleLabel(listOf(spark))?.let { "**Role:** $it" },
                    spark.promptContribution.takeIf { it.isNotBlank() },
                    currentPhase?.let { spark.phaseSection(it, heading = phaseHeading(it)) },
                ).joinToString("\n\n"),
            )
        }
    }

    /** Appends [text] behind a horizontal rule, or nothing at all when there is no text. */
    private fun StringBuilder.appendPart(text: String?) {
        if (text.isNullOrBlank()) return
        appendLine()
        appendLine("---")
        appendLine()
        appendLine(text)
    }

    private fun Spark.phaseSection(phase: CognitivePhase, heading: String): String? =
        phaseContributions[phase]
            ?.takeIf { it.isNotBlank() }
            ?.let { section -> "$heading\n\n$section" }

    private fun phaseHeading(phase: CognitivePhase): String = "### When ${phaseHeader(phase)}"

    private fun phaseHeader(phase: CognitivePhase): String = when (phase) {
        CognitivePhase.PERCEIVE -> "Perceiving"
        CognitivePhase.RECALL -> "Recalling"
        CognitivePhase.OBSERVE -> "Observing"
        CognitivePhase.PLAN -> "Planning"
        CognitivePhase.EXECUTE -> "Executing"
        CognitivePhase.LEARN -> "Learning"
    }

    /**
     * Concatenates each Spark's [Spark.agentRole] contribution in stack order.
     *
     * Sparks that don't contribute a role are skipped. Returns null when no Spark
     * contributes a role. Example: a Cooking spark stacked on a Project Management
     * spark yields "Project Manager + Cooking Domain".
     *
     * This is the whole stack's label. [buildSystemPrompt]'s header carries only the
     * [SparkLifetime.RUN] fragments, and renders a per-call spark's beside that spark.
     */
    fun effectiveAgentRole(): String? = roleLabel(sparks)

    private fun roleLabel(contributors: List<Spark>): String? =
        contributors
            .mapNotNull { it.agentRole?.takeIf { role -> role.isNotBlank() } }
            .takeIf { it.isNotEmpty() }
            ?.joinToString(" + ")

    /**
     * Union of every Spark's [Spark.requestedToolIds]. Use this when deciding which
     * tools to expose to the LLM; intersect with [effectiveAllowedTools] for narrowing.
     */
    fun effectiveRequestedTools(): Set<ToolId> {
        if (sparks.isEmpty()) return emptySet()
        return sparks.fold(mutableSetOf<ToolId>()) { acc, spark ->
            acc += spark.requestedToolIds
            acc
        }
    }

    /**
     * Computes the effective set of allowed tools given all Spark constraints.
     *
     * Uses intersection semantics: adding Sparks can only remove tools, never add them.
     *
     * @return The set of allowed tool IDs, or null if no Sparks constrain tools
     *         (meaning all tools are available)
     */
    fun effectiveAllowedTools(): Set<ToolId>? {
        val constrainingTools = sparks.mapNotNull { it.allowedTools }
        if (constrainingTools.isEmpty()) return null

        return constrainingTools.reduce { acc, tools -> acc.intersect(tools) }
    }

    /**
     * Computes the effective file access scope given all Spark constraints.
     *
     * - Read patterns: intersection (can only read what ALL allow)
     * - Write patterns: intersection (can only write what ALL allow)
     * - Forbidden patterns: union (blocked by ANY means blocked)
     *
     * @return The effective file access scope
     */
    fun effectiveFileAccess(): FileAccessScope {
        val constrainingScopes = sparks.mapNotNull { it.fileAccessScope }
        if (constrainingScopes.isEmpty()) return FileAccessScope.Permissive

        return constrainingScopes.reduce { acc, scope -> acc.intersect(scope) }
    }

    /**
     * Returns a human-readable description of the current cognitive state.
     *
     * Format: `[AFFINITY] → [Spark1] → [Spark2] → ...`
     *
     * @return A string representation of the stack
     */
    fun describe(): String = buildString {
        append("[${affinity.name}]")
        for (spark in sparks) {
            append(" → [${spark.name}]")
        }
    }

    /**
     * Checks if a Spark of the specified type is present on the stack.
     */
    inline fun <reified T : Spark> contains(): Boolean {
        return sparks.any { it is T }
    }

    /**
     * Finds the first Spark of the specified type on the stack.
     */
    inline fun <reified T : Spark> findSpark(): T? {
        return sparks.filterIsInstance<T>().firstOrNull()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || this::class != other::class) return false
        other as SparkStack
        return affinity == other.affinity && sparks == other.sparks
    }

    override fun hashCode(): Int {
        var result = affinity.hashCode()
        result = 31 * result + sparks.hashCode()
        return result
    }

    override fun toString(): String = describe()

    companion object {
        /**
         * Creates a new SparkStack with the given affinity and no Sparks.
         *
         * This is the primary factory method for creating SparkStacks.
         *
         * @param affinity The cognitive affinity for this stack
         * @return A new SparkStack with only the affinity set
         */
        fun withAffinity(affinity: CognitiveAffinity): SparkStack = SparkStack(
            affinity = affinity,
            sparks = emptyList(),
        )
    }
}

/**
 * Extension function for fluent Spark application.
 *
 * Allows chaining multiple Sparks in a single expression:
 * ```
 * SparkStack.withAffinity(ANALYTICAL)
 *     .with(projectSpark, roleSpark, languageSpark)
 * ```
 *
 * @param sparks The Sparks to push onto the stack
 * @return A new SparkStack with all Sparks applied in order
 */
fun SparkStack.with(vararg sparks: Spark): SparkStack {
    return sparks.fold(this) { stack, spark -> stack.push(spark) }
}
