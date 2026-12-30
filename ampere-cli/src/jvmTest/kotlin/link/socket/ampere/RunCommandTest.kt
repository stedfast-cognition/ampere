package link.socket.ampere

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer
import link.socket.ampere.agents.environment.workspace.ExecutionWorkspace
import link.socket.ampere.domain.arc.ArcRegistry
import link.socket.ampere.llm.UpstreamCompletion
import link.socket.ampere.llm.UpstreamLlmClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** `ampere run` (AMPR-559), against a scripted transport. */
class RunCommandTest {

    @TempDir
    lateinit var tempDir: File

    private val workspace by lazy { File(tempDir, "checkout").apply { mkdirs() } }
    private val client = ScriptedClient()

    @Test
    fun `a run whose steps succeed exits zero and prints each step's seat and outcome`() {
        val result = run("--goal", "Add a health note")

        assertEquals(0, result.statusCode, result.output)
        assertTrue("Arc startup-saas: pm, code, qa (host: pm)" in result.output, result.output)
        assertTrue("[code] Write the note: succeeded" in result.output, result.output)
        assertTrue("[qa] Review the note: succeeded" in result.output, result.output)
        assertEquals("healthy", File(workspace, "HEALTH.md").readText())
    }

    @Test
    fun `a run with a failed step exits non-zero`() {
        client.path = "../outside.md"

        val result = run("--goal", "Add a health note")

        assertEquals(1, result.statusCode, result.output)
        assertTrue("[code] Write the note: failed" in result.output, result.output)
        assertFalse(File(tempDir, "outside.md").exists())
    }

    @Test
    fun `an unknown arc lists the known ones and calls no model`() {
        val result = run("--goal", "x", "--arc", "no-such-arc")

        assertEquals(2, result.statusCode)
        ArcRegistry.list().forEach { assertTrue(it.name in result.output, result.output) }
        assertTrue(client.requests.isEmpty())
    }

    @Test
    fun `a YAML file is merged over the built-in arc it names`() {
        val file = File(tempDir, "mine.yaml").apply { writeText(arcYaml("Check spelling above all.")) }

        val result = run("--goal", "Add a health note", "--arc", file.path)

        assertEquals(0, result.statusCode, result.output)
        assertTrue("pm, code, qa" in result.output, "the roles the file leaves out: ${result.output}")
        assertTrue(client.requests.any { "Check spelling above all." in it }, "qa runs on the file's text")
    }

    @Test
    fun `with no --arc the workspace's own arc file is read`() {
        File(workspace, ".ampere").mkdirs()
        File(workspace, ".ampere/arc.yaml").writeText(arcYaml("Check spelling above all."))

        run("--goal", "Add a health note")

        assertTrue(client.requests.any { "Check spelling above all." in it })
    }

    @Test
    fun `an arc file that cannot be run is refused by name and calls no model`() {
        val file = File(tempDir, "bad.yaml")
        listOf(
            "name: startup-saas\nagents: []\nordr: [pm]" to "ordr",
            "name: startup-saas\nagents:\n  - role: qa\n  - role: qa" to "qa",
            "name: mine\nagents:\n  - role: qa\n    minimumRung: 2" to "minimumRung",
        ).forEach { (yaml, named) ->
            file.writeText(yaml)
            val result = run("--goal", "x", "--arc", file.path)

            assertEquals(2, result.statusCode, result.output)
            assertTrue(named in result.output, result.output)
        }
        assertTrue(client.requests.isEmpty())
    }

    private fun arcYaml(instructions: String) = """
        name: startup-saas
        agents:
          - role: qa
            instructions: $instructions
    """.trimIndent()

    private fun run(vararg arguments: String): CliktCommandTestResult {
        val context = AmpereContext(
            databasePath = File(tempDir, "test.db").absolutePath,
            workspace = ExecutionWorkspace(baseDirectory = workspace.absolutePath),
            monitoredDirectory = null,
        )
        return try {
            RunCommand({ context }, client.transport).test(arguments.toList())
        } finally {
            context.close()
        }
    }

    /**
     * Answers each kind of call a run makes: a perception, a two-step plan, the file to write,
     * and `qa`'s review.
     *
     * A proxy that builds its answer from JSON, because the request and response types of
     * [UpstreamLlmClient] are not on this module's compile classpath.
     */
    private class ScriptedClient {
        val requests = CopyOnWriteArrayList<String>()
        var path = "HEALTH.md"

        val transport: UpstreamLlmClient = Proxy.newProxyInstance(
            UpstreamLlmClient::class.java.classLoader,
            arrayOf(UpstreamLlmClient::class.java),
        ) { _, method, arguments ->
            if (method.name != "callWithPromptBoundary") throw UnsupportedOperationException(method.name)
            val request = arguments[0]
            val sent = json.encodeToString(json.serializersModule.serializer(request.javaClass), request)
            requests += sent
            UpstreamCompletion::class.java.constructors
                .single { it.parameterCount == 2 }
                .newInstance(completion(answer(sent)), null)
        } as UpstreamLlmClient

        private fun answer(sent: String): String = when {
            "perception module" in sent -> "[]"
            "relative/path/to/file.kt" in sent -> """{"files":[{"path":"$path","content":"healthy"}]}"""
            "\\\"steps\\\"" in sent -> PLAN
            else -> "No problems found."
        }

        private fun completion(content: String): Any = json.decodeFromString(
            json.serializersModule.serializer(Class.forName("com.aallam.openai.api.chat.ChatCompletion")),
            """
            {"id":"scripted","created":0,"model":"scripted","choices":[
              {"index":0,"message":{"role":"assistant","content":${JsonPrimitive(content)}}}
            ]}
            """.trimIndent(),
        )

        private companion object {
            val json = Json { ignoreUnknownKeys = true }

            const val PLAN = """{"steps":[
                {"description":"Write the note","toolToUse":"code/write_code_file","seat":"code","requiresPreviousStep":false},
                {"description":"Review the note","toolToUse":null,"seat":"qa","requiresPreviousStep":true}
            ],"estimatedComplexity":2,"requiresHumanInput":false}"""
        }
    }
}
