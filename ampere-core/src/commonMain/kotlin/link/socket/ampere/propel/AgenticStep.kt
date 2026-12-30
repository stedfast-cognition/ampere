package link.socket.ampere.propel

import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.ChatRole
import com.aallam.openai.api.chat.ToolCall
import com.aallam.openai.api.core.FinishReason
import com.aallam.openai.api.core.Parameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import link.socket.ampere.agents.domain.outcome.ContentOrigin
import link.socket.ampere.agents.domain.outcome.ExecutionOutcome
import link.socket.ampere.agents.domain.outcome.originOfAll
import link.socket.ampere.agents.domain.reasoning.AgentReasoning
import link.socket.ampere.agents.domain.reasoning.ConversationRoute
import link.socket.ampere.agents.domain.reasoning.ConversationTurn
import link.socket.ampere.agents.domain.reasoning.PromptTokenEstimator
import link.socket.ampere.agents.domain.reasoning.StepResult
import link.socket.ampere.agents.domain.reasoning.estimateRequestTokens
import link.socket.ampere.agents.domain.task.Task
import link.socket.ampere.agents.execution.DispatchArguments
import link.socket.ampere.agents.execution.PreDispatchCheck
import link.socket.ampere.agents.execution.PreDispatchVerdict
import link.socket.ampere.agents.execution.SchemaValidation
import link.socket.ampere.agents.execution.ToolArgumentSchema
import link.socket.ampere.agents.execution.dataBlock
import link.socket.ampere.agents.execution.describeResult
import link.socket.ampere.agents.execution.request.ExecutionRequest
import link.socket.ampere.agents.execution.tools.FunctionTool
import link.socket.ampere.agents.execution.tools.Tool
import link.socket.ampere.llm.upstreamRefusal

private typealias WireTool = com.aallam.openai.api.chat.Tool

/**
 * One tool-less step carried out over several model turns (AMPR-556). Built for one step by
 * `SparkBasedAgent.executeAgenticStep` and [run] once.
 *
 * A turn sends the whole conversation. When the reply calls tools, each call is run in order,
 * one at a time, and answered; when it calls none, its text is the step's result. Every call
 * goes through [AgentReasoning.executeTool], the door every other tool call takes, so it has
 * the same permission gate, tool events and outcome row.
 *
 * Every call is answered, because a provider refuses a conversation with one left open. A name
 * the model made up and arguments that miss the tool's schema are answered with what was wrong,
 * and nothing runs. The arguments are checked here first, so the engine never has a reason to
 * make a parameter call for them.
 *
 * @param opening The user message the conversation starts with.
 * @param tools What the model is offered, each with an `argumentSchema`.
 * @param request What each call is dispatched with, its arguments aside.
 * @param priorOrigin The origin of the earlier results that [opening] shows.
 * @param admit See `SparkBasedAgent.executeAgenticStep`.
 */
internal class AgenticStep(
    private val step: Task,
    private val description: String,
    opening: String,
    private val route: ConversationRoute,
    tools: List<FunctionTool<*>>,
    private val reasoning: AgentReasoning,
    private val maxOutputTokens: Int,
    private val controls: StepLoopControls,
    private val request: ExecutionRequest<*>,
    priorOrigin: ContentOrigin,
    private val admit: suspend (Tool<*>?) -> StepResult?,
) {

    private val bounds = controls.bounds
    private val offered: Map<String, FunctionTool<*>> = wireNames(tools)
    private val declared: List<WireTool> = offered.map { (name, tool) ->
        WireTool.function(
            name = name,
            description = tool.description,
            parameters = Parameters(wireSchema(tool.argumentSchema ?: JsonObject(emptyMap()))),
        )
    }

    private val conversation = mutableListOf(ChatMessage(role = ChatRole.User, content = opening))

    /** Whether everything shown to the model so far is the run's own. The answer inherits it. */
    private var origin: ContentOrigin = priorOrigin

    /** Tokens of the turns made. */
    private var spent = 0

    /** What the last turn read as reported, and how much of [conversation] that was. */
    private var lastRead: Pair<Int, Int>? = null

    suspend fun run(): StepResult {
        for (turn in 1..bounds.maxTurns) {
            // A tool's executor turns a cancellation into a failed outcome, so it is looked for here.
            currentCoroutineContext().ensureActive()
            if (turn > 1) admit(null)?.let { return it }

            val room = roomFor(turn)
            if (room is Room.None) {
                return failed("has no room left for the turn that would answer it: ${room.cap}")
            }

            val reply = try {
                reasoning.converse(
                    route = route,
                    messages = conversation.toList(),
                    tools = declared,
                    maxTokens = maxOutputTokens,
                    mayCallTools = room is Room.ToCallTools,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return StepResult.failure(
                    description = description,
                    error = "Step ${step.id} failed on model turn $turn: ${e::class.simpleName}: ${e.message}",
                    isCritical = true,
                    refusal = e.upstreamRefusal(),
                )
            }
            spent += reply.inputTokens + reply.outputTokens
            lastRead = reply.inputTokens to conversation.size

            val calls = reply.toolCalls.filterIsInstance<ToolCall.Function>()
            if (room is Room.ToAnswer || calls.isEmpty()) return answerFrom(reply, room)

            conversation += ChatMessage(
                role = ChatRole.Assistant,
                content = reply.message.content,
                toolCalls = calls,
            )
            for (call in calls) {
                when (val answered = answer(call)) {
                    is Answered.WithResult -> show(call, answered)
                    is Answered.WithEnd -> return answered.result
                }
            }
        }
        // The last turn may not call tools, so it returned.
        error("step ${step.id} went past its last turn")
    }

    private fun answerFrom(reply: ConversationTurn, room: Room): StepResult {
        val text = reply.message.content.orEmpty().trim()
        return when {
            text.isNotEmpty() -> StepResult.success(description = description, details = text).withOrigin(origin)
            room is Room.ToAnswer -> failed("wrote nothing on its last turn, which was its last because of ${room.cap}")
            reply.finishReason == FinishReason.Length.value ->
                failed("was cut off at its output cap of $maxOutputTokens tokens before it wrote anything")
            else -> failed("produced no text, so it reached no conclusion for the steps after it to read")
        }
    }

    private fun failed(what: String): StepResult = StepResult.failure(
        description = description,
        error = "Step ${step.id} $what.",
        isCritical = true,
    )

    // Room.

    /** What the caps leave the next turn. */
    private sealed interface Room {

        data object ToCallTools : Room

        /** One turn and no more, because of [cap]. */
        data class ToAnswer(val cap: String) : Room

        data class None(val cap: String) : Room
    }

    /**
     * Sizes the next turn at its largest: what it reads plus the whole output cap. It may call
     * tools only when a turn after it, reading all that and one more result, would still fit.
     */
    private fun roomFor(turn: Int): Room {
        val reads = nextInput()
        val holds = reads + maxOutputTokens
        val tokenCap = "maxTokens = ${bounds.maxTokens}, of which $spent are spent"
        val window = route.contextWindow
        val windowCap = "the context window of ${route.configuration.model.name}, $window tokens"

        if (spent + holds > bounds.maxTokens) return Room.None(tokenCap)
        if (window != null && holds > window) return Room.None(windowCap)

        if (turn == bounds.maxTurns) return Room.ToAnswer("maxTurns = ${bounds.maxTurns}")
        val holdsNext = holds + largestResult() + maxOutputTokens
        if (spent + holds + holdsNext > bounds.maxTokens) return Room.ToAnswer(tokenCap)
        if (window != null && holdsNext > window) return Room.ToAnswer(windowCap)
        return Room.ToCallTools
    }

    /**
     * What the next turn will read: the estimate, or what the last turn was reported to read
     * plus an estimate of what was added since, whichever is more.
     */
    private fun nextInput(): Int {
        val system = ChatMessage(role = ChatRole.System, content = route.systemPrompt.text)
        val estimated = estimateRequestTokens(listOf(system) + conversation, declared)
        val (read, upTo) = lastRead ?: return estimated
        return maxOf(estimated, read + estimateRequestTokens(conversation.drop(upTo)))
    }

    private fun largestResult(): Int =
        PromptTokenEstimator.estimateInputTokens(listOf(dataBlock("[external] "))) +
            PromptTokenEstimator.estimateInputTokens(listOf("x".repeat(bounds.toolResultChars)))

    // Calls.

    /** What came of one call. */
    private sealed interface Answered {

        data class WithResult(val text: String, val origin: ContentOrigin) : Answered

        /** The step ends here with [result], and the conversation is dropped. */
        data class WithEnd(val result: StepResult) : Answered
    }

    /** The answer [call] gets when nothing ran: the run's own words. */
    private fun notRun(why: String): Answered = Answered.WithResult("Nothing ran: $why", ContentOrigin.Own)

    private suspend fun answer(call: ToolCall.Function): Answered {
        val name = call.function.nameOrNull.orEmpty()
        val tool = offered[name]
            ?: return notRun("there is no tool named '$name'. The tools are ${offered.keys.joinToString()}.")
        val arguments = argumentsOf(call)
            ?: return notRun("the arguments of '$name' are not one JSON object.")
        val checked = ToolArgumentSchema.validate(tool.argumentSchema ?: JsonObject(emptyMap()), arguments)
        if (checked is SchemaValidation.Invalid) return notRun("${checked.message}.")

        admit(tool)?.let { return Answered.WithEnd(it) }

        val check = LoopCallCheck(step, tool, controls.gate)
        // The arguments as the model wrote them: the engine makes the same check over them, and
        // one that ran over its own output could fail on a default the schema got wrong.
        val outcome = withContext(check) { reasoning.executeTool(tool, request.withLoopArguments(arguments)) }
        currentCoroutineContext().ensureActive()

        return when (val decided = check.decision) {
            is LoopCallDecision.Stop -> Answered.WithEnd(
                StepResult.skip(
                    description = description,
                    reason = "Skipped: the plan gate stopped the run at a call to '${tool.id}' (${decided.reason})",
                ).withOrigin(ContentOrigin.Own),
            )
            is LoopCallDecision.Refuse -> notRun("the call was refused: ${decided.reason}")
            LoopCallDecision.Proceed -> resultOf(tool, outcome)
            // The engine turned the call away before it reached the check, or the gate threw.
            null -> notRun(outcome.describeResult())
        }
    }

    private fun resultOf(tool: FunctionTool<*>, outcome: ExecutionOutcome): Answered = when (outcome) {
        is ExecutionOutcome.Held -> Answered.WithEnd(
            StepResult.held(
                description = description,
                reason = outcome.reason,
                reference = outcome.reference,
            ).withOrigin(tool.resultOrigin),
        )
        is ExecutionOutcome.Success -> Answered.WithResult(
            text = outcome.describeResult().ifBlank { "The tool succeeded and returned no text." },
            origin = tool.resultOrigin,
        )
        is ExecutionOutcome.Failure -> Answered.WithResult(
            text = "The tool failed: ${outcome.describeResult()}",
            origin = tool.resultOrigin,
        )
        ExecutionOutcome.Blank -> Answered.WithResult("The tool had nothing to do.", ContentOrigin.Own)
    }

    /** Puts [answered] in the conversation as the answer to [call], as one data block. */
    private fun show(call: ToolCall.Function, answered: Answered.WithResult) {
        origin = originOfAll(listOf(origin, answered.origin))
        // Raised as the result joins the conversation, which is before the turn that sends it.
        if (answered.origin == ContentOrigin.External) controls.showingExternal()
        val label = if (answered.origin == ContentOrigin.Own) "[own]" else "[external]"
        conversation += ChatMessage(
            role = ChatRole.Tool,
            content = dataBlock("$label ${answered.text.clippedTo(bounds.toolResultChars)}"),
            toolCallId = call.id,
        )
    }

    /** The arguments [call] was made with, or null when they are not a JSON object. No text means none. */
    private fun argumentsOf(call: ToolCall.Function): JsonObject? {
        val written = call.function.argumentsOrNull.orEmpty()
        if (written.isBlank()) return JsonObject(emptyMap())
        return try {
            Json.parseToJsonElement(written) as? JsonObject
        } catch (e: SerializationException) {
            null
        }
    }
}

/**
 * Asks [gate] about one call of a looping step at the engine's dispatch funnel, where the
 * arguments are final (AMPR-556). It stands in for the step's [StepArgumentGate] while the call
 * runs, which refuses every tool in a step that nominates none.
 */
private class LoopCallCheck(
    private val step: Task,
    private val tool: Tool<*>,
    private val gate: PlanGate,
) : PreDispatchCheck() {

    /** What the gate said. Null until it has answered. */
    var decision: LoopCallDecision? = null
        private set

    override suspend fun review(tool: Tool<*>, call: DispatchArguments): PreDispatchVerdict {
        val shown = step.asGateStep()
        if (tool.id != this.tool.id || !call.visible || shown == null) {
            return PreDispatchVerdict.Refuse("this is not the call step '${step.id}' made")
        }
        val decided = gate.reviewLoopCall(step = shown, toolId = tool.id, arguments = call.arguments)
        decision = decided
        return when (decided) {
            LoopCallDecision.Proceed -> PreDispatchVerdict.Proceed(reviewed = true)
            is LoopCallDecision.Refuse -> PreDispatchVerdict.Refuse(decided.reason)
            is LoopCallDecision.Stop -> PreDispatchVerdict.Refuse("stopped at the plan gate: ${decided.reason}")
        }
    }
}

private fun ExecutionRequest<*>.withLoopArguments(arguments: JsonObject): ExecutionRequest<*> =
    copy(arguments = arguments)

private const val MAX_WIRE_NAME = 64
private val NOT_WIRE_SAFE = Regex("[^A-Za-z0-9_-]")

/**
 * [tools] by the name each is offered under. A tool id may hold characters no provider takes in
 * a function name, a seat's `/` among them, so each is replaced; two ids that come out the same
 * are numbered apart. The order is the caller's, so the same tools always get the same names.
 */
internal fun wireNames(tools: List<FunctionTool<*>>): Map<String, FunctionTool<*>> {
    val named = linkedMapOf<String, FunctionTool<*>>()
    tools.forEach { tool ->
        val safe = tool.id.replace(NOT_WIRE_SAFE, "_")
        val base = (if (safe.firstOrNull()?.let { it.isLetter() || it == '_' } == true) safe else "_$safe")
            .take(MAX_WIRE_NAME)
        val name = generateSequence(1) { it + 1 }
            .map { n -> if (n == 1) base else "_$n".let { base.take(MAX_WIRE_NAME - it.length) + it } }
            .first { it !in named }
        named[name] = tool
    }
    return named
}

/** [schema] as a function's parameters: providers want `type` and `properties`, which the subset leaves out. */
private fun wireSchema(schema: JsonObject): JsonObject = JsonObject(
    mapOf("type" to JsonPrimitive("object"), "properties" to JsonObject(emptyMap())) + schema,
)

private const val CLIP_BREAK = "\n… (truncated)\n"

/** This text in at most [limit] characters: whole, or two thirds of its opening and a third of its end. */
internal fun String.clippedTo(limit: Int): String {
    if (length <= limit) return this
    val budget = limit - CLIP_BREAK.length
    if (budget <= 0) return take(limit)
    val tail = budget / 3
    return take(budget - tail) + CLIP_BREAK + takeLast(tail)
}
