package link.socket.ampere.llm

import com.aallam.openai.api.exception.AuthenticationException
import com.aallam.openai.api.exception.InvalidRequestException
import com.aallam.openai.api.exception.OpenAIError
import com.aallam.openai.api.exception.OpenAIErrorDetails
import com.aallam.openai.api.exception.PermissionException
import com.aallam.openai.api.exception.RateLimitException
import com.aallam.openai.api.exception.UnknownAPIException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * AMPR-520: which failures of a model call are refusals, and which of those a retry can help.
 */
class UpstreamRefusalTest {

    @Test
    fun `a transport's own refusal is read as it was stated`() {
        val refusal = UpstreamRefusal(retryCanHelp = false, code = "out_of_credit", status = 402)

        assertEquals(refusal, UpstreamRefusedException(refusal, "no credit left").upstreamRefusal())
    }

    @Test
    fun `a refusal wrapped in another exception is found through its cause`() {
        val refusal = UpstreamRefusal(retryCanHelp = true, code = "busy")
        val wrapped =
            RuntimeException("call failed", IllegalStateException("proxy", UpstreamRefusedException(refusal, "busy")))

        assertEquals(refusal, wrapped.upstreamRefusal())
    }

    @Test
    fun `the bundled client's API exceptions are read by status`() {
        assertEquals(
            UpstreamRefusal(retryCanHelp = false, code = "invalid_api_key", status = 401),
            AuthenticationException(401, error(code = "invalid_api_key")).upstreamRefusal(),
        )
        assertEquals(
            UpstreamRefusal(retryCanHelp = false, code = "insufficient_credit", status = 402),
            UnknownAPIException(402, error(code = "insufficient_credit")).upstreamRefusal(),
        )
        assertEquals(
            UpstreamRefusal(retryCanHelp = true, code = "flagged", status = 403),
            PermissionException(403, error(code = "flagged")).upstreamRefusal(),
        )
        assertEquals(
            UpstreamRefusal(retryCanHelp = true, code = "rate_limit_exceeded", status = 429),
            RateLimitException(429, error(code = "rate_limit_exceeded")).upstreamRefusal(),
        )
    }

    @Test
    fun `a spent quota is a 429 no retry can help`() {
        assertEquals(
            UpstreamRefusal(retryCanHelp = false, code = "insufficient_quota", status = 429),
            RateLimitException(429, error(code = "insufficient_quota")).upstreamRefusal(),
        )
    }

    @Test
    fun `an error with no code is named by its type`() {
        assertEquals(
            "rate_limit_error",
            RateLimitException(429, error(code = null, type = "rate_limit_error")).upstreamRefusal()?.code,
        )
    }

    @Test
    fun `any other failure is not a refusal`() {
        assertNull(IllegalStateException("timed out").upstreamRefusal())
        assertNull(InvalidRequestException(400, error(code = "context_length_exceeded")).upstreamRefusal())
        assertNull(UnknownAPIException(500, error(code = "server_error")).upstreamRefusal())
    }

    private fun error(code: String?, type: String? = null): OpenAIError =
        OpenAIError(OpenAIErrorDetails(code = code, message = "refused", type = type))
}
