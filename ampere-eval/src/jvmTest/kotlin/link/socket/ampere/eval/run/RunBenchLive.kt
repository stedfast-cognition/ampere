package link.socket.ampere.eval.run

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlinx.datetime.Clock
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.llm.BundledUpstreamLlmClient
import link.socket.ampere.llm.UpstreamLlmClient

/**
 * The live run bench (AMPR-555): every arm over the corpus, each a real hosted run on
 * [BundledUpstreamLlmClient], recorded to `recorded/<arm>.jsonl`.
 *
 * ```
 * ./gradlew :ampere-eval:runBenchLive -PrunDryRun=true     # the plan and its call count, nothing sent
 * ./gradlew :ampere-eval:runBenchLive                      # spends money
 * ./gradlew :ampere-eval:runBenchLive -PrunArms=solo-large -PrunCases=stock-ledger -PrunRepeats=1
 * ```
 *
 * It does nothing unless the task set [DIR_PROPERTY], which CI never does. An arm whose credential
 * is absent is skipped and named.
 */
internal object RunBenchLive {

    const val DIR_PROPERTY: String = "ampere.eval.runDir"
    const val DEFAULT_REPEATS: Int = 3
    const val RECORDED_DIR: String = "recorded"

    /** What a skipped arm is missing: both shipped arms run on one maker's models. */
    const val CREDENTIAL: String = "anthropic_api_key (local.properties)"

    class Settings(
        val outputDirectory: Path?,
        val dryRun: Boolean = false,
        val arms: Set<String>? = null,
        val cases: Set<String>? = null,
        val repeats: Int = DEFAULT_REPEATS,
        val apiKey: String? = AIProvider_Anthropic.apiToken,
        val transport: UpstreamLlmClient = BundledUpstreamLlmClient,
        val log: (String) -> Unit = ::println,
    )

    data class Outcome(val ran: List<String> = emptyList(), val skipped: List<String> = emptyList())

    fun settingsFromProperties(): Settings = Settings(
        outputDirectory = System.getProperty(DIR_PROPERTY)?.let(Path::of),
        dryRun = System.getProperty("ampere.eval.run.dryRun")?.toBooleanStrict() ?: false,
        arms = names("ampere.eval.run.arms"),
        cases = names("ampere.eval.run.cases"),
        repeats = System.getProperty("ampere.eval.run.repeats")?.toInt() ?: DEFAULT_REPEATS,
    )

    suspend fun run(settings: Settings): Outcome {
        val directory = settings.outputDirectory
        if (directory == null) {
            settings.log(
                "[run-bench-live] skipped: -D$DIR_PROPERTY is not set. Run ./gradlew :ampere-eval:runBenchLive.",
            )
            return Outcome()
        }
        val cases = chosen("case", RunBenchCorpus.cases, settings.cases) { it.id }
        val arms = chosen("arm", RunArms.all(settings.transport), settings.arms) { it.id }
        val hasKey = !settings.apiKey.isNullOrBlank() && settings.apiKey != "placeholder"

        logPlan(settings, cases, arms, hasKey)
        val skipped = if (hasKey) emptyList() else arms.map { it.id }
        if (settings.dryRun || !hasKey) return Outcome(skipped = skipped)

        val recorded = Files.createDirectories(directory.resolve(RECORDED_DIR))
        for (arm in arms) {
            val file = recorded.resolve("${arm.id}.jsonl")
            Files.deleteIfExists(file)
            // Appended call by call, so an interrupted run keeps what it paid for.
            val recorder = RunRecorder { call ->
                Files.writeString(
                    file,
                    RecordedRunCall.encodeLines(listOf(call)),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND,
                )
            }
            val report = withRunHost(Clock.System) { host ->
                RunBench(host, recorder).run(cases, listOf(arm), settings.repeats, onRecord = { record ->
                    settings.log("[run-bench-live] ${record.key}: met=${record.goalMet} status=${record.status}")
                })
            }
            settings.log("[run-bench-live] ${recorder.calls.size} call(s) -> $file\n${report.render()}")
        }
        return Outcome(ran = arms.map { it.id })
    }

    /** PERCEIVE, PLAN, one re-plan when the plan is over the cap, and the steps. LEARN calls no model. */
    fun mostCallsPerRun(arm: RunArm): Int = 1 + arm.policy.cycles * (2 + requireNotNull(arm.policy.maxStepsPerCycle))

    private fun logPlan(settings: Settings, cases: List<RunCase>, arms: List<RunArm>, hasKey: Boolean) {
        val runsPerArm = cases.size * settings.repeats
        val lines = buildList {
            add("${if (settings.dryRun) "dry run, nothing is sent" else "plan"}: ${arms.size} arm(s)")
            add("  goals: ${cases.joinToString { it.id }}")
            for (arm in arms) {
                val seats = arm.seats.values.joinToString { "${it.role.value}=${it.aiConfiguration.model.name}" }
                val most = mostCallsPerRun(arm)
                add(
                    "  ${arm.id} ($seats): ${cases.size} goal(s) x ${settings.repeats} repeat(s) = " +
                        "$runsPerArm run(s), at most $most model calls each = ${runsPerArm * most}",
                )
                if (!hasKey) add("  ${arm.id}: skipped, missing $CREDENTIAL")
            }
            add("  total: at most ${arms.sumOf { runsPerArm * mostCallsPerRun(it) }} model calls")
        }
        lines.forEach { settings.log("[run-bench-live] $it") }
    }

    private fun <T> chosen(kind: String, all: List<T>, wanted: Set<String>?, id: (T) -> String): List<T> {
        val unknown = wanted.orEmpty() - all.map(id).toSet()
        require(unknown.isEmpty()) { "No $kind named $unknown; known: ${all.map(id)}" }
        return if (wanted == null) all else all.filter { id(it) in wanted }
    }

    private fun names(property: String): Set<String>? =
        System.getProperty(property)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
}
