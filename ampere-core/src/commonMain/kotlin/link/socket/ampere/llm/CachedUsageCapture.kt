package link.socket.ampere.llm

import io.ktor.client.plugins.api.ClientPlugin
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.statement.bodyAsText
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import link.socket.ampere.agents.domain.reasoning.TokenUsageExtractor
import link.socket.ampere.api.model.TokenUsage

/**
 * Where [CachedUsagePlugin] leaves one call's cached-input counts (AMPR-521).
 *
 * The counts are in the response body, and the openai-client decodes that body
 * into a type without them before anyone else sees it. A caller that wants them
 * runs the call inside this context element and reads [usage] afterwards. Being
 * per call, it keeps concurrent calls on one shared client apart.
 */
internal class CachedUsageCapture : AbstractCoroutineContextElement(CachedUsageCapture) {

    /** Null until a response reports a cache count. */
    var usage: TokenUsage? = null

    companion object Key : CoroutineContext.Key<CachedUsageCapture>
}

/**
 * Reads the cached-input counts of a response into the calling coroutine's
 * [CachedUsageCapture]. Without one it does nothing, so streaming and every
 * other endpoint of the client are untouched.
 *
 * Ktor holds a non-streaming body in memory and lets it be read more than once,
 * so the client still decodes the response as usual. Accounting never fails a
 * call: a body that is not the expected JSON leaves the capture empty.
 */
internal val CachedUsagePlugin: ClientPlugin<Unit> = createClientPlugin("AmpereCachedUsage") {
    onResponse { response ->
        val capture = currentCoroutineContext()[CachedUsageCapture] ?: return@onResponse
        capture.usage = try {
            (Json.parseToJsonElement(response.bodyAsText()) as? JsonObject)
                ?.let(TokenUsageExtractor::cachedUsageFromOpenAiEnvelope)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (unreadable: Exception) {
            null
        }
    }
}
