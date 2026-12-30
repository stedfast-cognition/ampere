package link.socket.ampere.agents.execution.executor.acp

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What a consumer decides about a harness beyond the spark's file access scope (AMPR-492).
 *
 * The scope says which paths may be read and written; it has nothing to say about a shell
 * command, a hung turn or an agent that ignores a cancel. Those are here, with defaults that
 * err toward refusing.
 *
 * @property shell Whether the harness may run shell commands (an ACP tool call of kind
 *   `execute`). [ShellAccess.Deny] by default: a command's effects are not paths the fence
 *   can check before they happen.
 * @property cancelGrace How long a cancelled turn waits for the agent to answer
 *   `session/cancel` with `cancelled` before the connection is closed and the process ended.
 * @property promptTimeout How long one turn may run before it is cancelled and reported as a
 *   timeout. Null — the default — is no limit: a harness working a real step may need
 *   minutes, and a run's own wall-clock quota is the Breaker's to enforce.
 * @property startTimeout How long a freshly spawned agent gets to answer `initialize`.
 * @property allowUnreportedSpend Whether a harness that does not report its token usage may
 *   run a step while a token quota is set (AMPR-562). False by default: the quota cannot see
 *   that spend, so the step is refused. Set it when the quota is only meant for in-process
 *   calls, or the harness is on a flat-rate plan. What the harness spends then stays uncounted.
 */
data class HarnessPolicy(
    val shell: ShellAccess = ShellAccess.Deny,
    val cancelGrace: Duration = 5.seconds,
    val promptTimeout: Duration? = null,
    val startTimeout: Duration = 30.seconds,
    val allowUnreportedSpend: Boolean = false,
) {

    enum class ShellAccess {
        Deny,
        Allow,
    }
}
