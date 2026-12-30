package link.socket.ampere.eval.run

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * AMPR-555 task 4. The last test is the live run and does nothing unless `runBenchLive` set the
 * directory property; the others are offline and run in plain `jvmTest`.
 */
class RunBenchLiveTest {

    private val lines = mutableListOf<String>()
    private val transport = ScriptedTransport(PlaybackClock(), ScriptedTransport::seatsShownIn) { "ANSWER: 21" }

    @Test
    fun `with no directory it sends nothing`() = runBlocking<Unit> {
        val outcome = RunBenchLive.run(
            RunBenchLive.Settings(outputDirectory = null, apiKey = "k", transport = transport, log = lines::add),
        )
        assertEquals(RunBenchLive.Outcome(), outcome)
        assertTrue("skipped" in lines.single())
        assertEquals(emptyList(), transport.calls.toList())
    }

    @Test
    fun `a dry run prints the call count and sends nothing`() = runBlocking<Unit> {
        val directory = createTempDirectory("run-bench")
        val outcome = RunBenchLive.run(settings(directory, apiKey = "k", dryRun = true))

        assertEquals(RunBenchLive.Outcome(), outcome)
        assertEquals(emptyList(), transport.calls.toList())
        assertEquals(emptyList(), Files.list(directory).toList())
        // 2 arms, 8 goals, 3 repeats, at most 8 calls a run.
        assertTrue("total: at most 384 model calls" in lines.joinToString("\n"), lines.toString())
    }

    @Test
    fun `an arm with no credential is skipped and named`() = runBlocking<Unit> {
        val outcome = RunBenchLive.run(settings(createTempDirectory("run-bench"), apiKey = "placeholder"))

        assertEquals(listOf(RunArms.SOLO_LARGE, RunArms.TRIO_TIERED), outcome.skipped)
        assertEquals(emptyList(), transport.calls.toList())
        assertTrue(lines.any { "trio-tiered: skipped, missing" in it }, lines.toString())
    }

    @Test
    fun `a run writes one recording per arm and it replays`() = runBlocking<Unit> {
        val directory = createTempDirectory("run-bench")
        RunBenchLive.run(settings(directory, apiKey = "k", cases = setOf("build-duration", "divisor-count")))

        val calls = RunArms.all(transport).flatMap {
            RecordedRunCall.decodeLines(directory.resolve("recorded/${it.id}.jsonl").readText())
        }
        assertEquals(transport.calls.size, calls.size)

        val live = transport.calls.size
        val clock = PlaybackClock()
        val report = withRunHost(clock) { host ->
            RunBench(host, RunPlayback(calls, clock)).run(
                cases = RunBenchCorpus.cases.filter { it.id in setOf("build-duration", "divisor-count") },
                arms = RunArms.all(transport),
                repeats = RunBenchLive.DEFAULT_REPEATS,
            )
        }
        assertEquals(live, transport.calls.size, "the replay made no call of its own")
        assertEquals(listOf(3, 3), report.arms.map { it.goalsMet })
    }

    @Test
    fun `the environment's key is the one sent`() = runBlocking<Unit> {
        val sent = mutableListOf<List<String>?>()
        val http = HttpClient(
            MockEngine { request ->
                sent += request.headers.getAll("x-api-key")
                respond("""{"id": "m", "content": [{"type": "text", "text": "ANSWER: 21"}]}""")
            },
        )
        val arm = RunArms.soloLarge(RunBenchLive.transportWithKey("from-the-environment", http))
        withRunHost(PlaybackClock()) { RunBench(it).run(RunBenchCorpus.cases.take(1), listOf(arm)) }

        assertEquals(setOf<List<String>?>(listOf("from-the-environment")), sent.toSet())
    }

    /** The live run. `./gradlew :ampere-eval:runBenchLive`. */
    @Test
    fun `records every live arm when asked`() = runBlocking<Unit> {
        RunBenchLive.run(RunBenchLive.settingsFromProperties())
    }

    private fun settings(
        directory: Path,
        apiKey: String,
        dryRun: Boolean = false,
        cases: Set<String>? = null,
    ) = RunBenchLive.Settings(
        outputDirectory = directory,
        dryRun = dryRun,
        cases = cases,
        apiKey = apiKey,
        transport = transport,
        log = lines::add,
    )
}
