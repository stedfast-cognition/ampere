package link.socket.ampere

import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import link.socket.ampere.agents.environment.workspace.ExecutionWorkspace
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.domain.arc.ArcAgentConfig
import link.socket.ampere.domain.arc.ArcConfig
import link.socket.ampere.domain.arc.ArcOutcome
import link.socket.ampere.domain.arc.TerminationReason
import link.socket.ampere.llm.UpstreamLlmClient
import link.socket.ampere.llm.UpstreamRefusal
import link.socket.ampere.llm.UpstreamRefusedException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The runtime `--use-arc-phases` builds (AMPR-551): its agents reach the transport, on the model
 * the user configured. Both the dashboard and the headless path build theirs here.
 */
class ArcRuntimeWiringTest {

    @Test
    fun `an arc agent calls the transport with the configured model`(@TempDir tempDir: File) {
        val configured = AIConfiguration_Default(
            provider = AIProvider_Anthropic,
            model = AIModel_Claude.Opus_4_8,
        )

        assertEquals(setOf<AIModel>(AIModel_Claude.Opus_4_8), modelsCalled(tempDir, configured))
    }

    @Test
    fun `with no configured model an arc agent calls the goal path's fallback`(@TempDir tempDir: File) {
        assertEquals(setOf<AIModel>(AIModel_Claude.Sonnet_5), modelsCalled(tempDir, aiConfiguration = null))
    }

    /** Run a one-role arc against a transport that refuses for good, which ends it on its first tick. */
    private fun modelsCalled(tempDir: File, aiConfiguration: AIConfiguration?): Set<AIModel> {
        val workspace = File(tempDir, "checkout").apply { mkdirs() }
        File(workspace, "README.md").writeText("# WiringProject\n\nA test project.")
        File(workspace, "AGENTS.md").writeText(
            """
            # AGENTS

            ## Dependencies
            - Kotlin

            ## Conventions
            - Use suspend functions

            ## Architecture
            - Layered
            """.trimIndent(),
        )
        val client = RefusingClient()
        val agentScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val context = AmpereContext(
            databasePath = File(tempDir, "test.db").absolutePath,
            workspace = ExecutionWorkspace(baseDirectory = workspace.absolutePath),
            monitoredDirectory = null,
            aiConfiguration = aiConfiguration,
        )
        try {
            val runtime = AmpereCommand.createArcRuntime(
                context = context,
                arcConfig = ArcConfig(name = "wiring-arc", agents = listOf(ArcAgentConfig(role = "code"))),
                agentScope = agentScope,
                upstreamLlmClient = client.transport,
            )

            val outcome = assertIs<ArcOutcome.Completed>(runBlocking { runtime.execute("Add a health check") })

            assertEquals(TerminationReason.MODEL_REFUSED, outcome.flowResult.terminationReason)
            assertTrue(client.models.isNotEmpty(), "the run's agent must reach the transport")
            return client.models.toSet()
        } finally {
            agentScope.cancel()
            context.close()
        }
    }

    /**
     * Records the model of every call and refuses it. A proxy, because the request and response
     * types of [UpstreamLlmClient] are not on this module's compile classpath.
     */
    private class RefusingClient {
        val models = CopyOnWriteArrayList<AIModel>()

        val transport: UpstreamLlmClient = Proxy.newProxyInstance(
            UpstreamLlmClient::class.java.classLoader,
            arrayOf(UpstreamLlmClient::class.java),
        ) { _, method, arguments ->
            val configuration = arguments.orEmpty().filterIsInstance<AIConfiguration>().singleOrNull()
                ?: throw UnsupportedOperationException(method.name)
            models += configuration.model
            throw UpstreamRefusedException(
                refusal = UpstreamRefusal(retryCanHelp = false, code = "insufficient_credit", status = 402),
                message = "the transport refused the call",
            )
        } as UpstreamLlmClient
    }
}
