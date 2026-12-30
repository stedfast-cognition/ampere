# Arcs

An **Arc** is a workflow pattern that defines how agents coordinate to accomplish a goal. The term has a double meaning:

1. **Electrical arc**: A high-energy discharge between two points
2. **Character arc**: The transformation journey of a protagonist

Just as agents evolve through [Sparks](./CORE_CONCEPTS.md), they follow Arcs to move work from inception to completion.

## Arc Structure

Every arc has three phases:

> **Status (verified against `main`, 2026-10-10).** The three phases run, but
> several of the behaviours below are narrower in code than the words suggest.
> Each one is flagged inline with the ticket that closes it; the parent epic is
> [AMPR-385](https://linear.app/miley/issue/AMPR-385). Read
> [`docs/concepts/propel-loop.md`](concepts/propel-loop.md) for what a consumer
> can drive today.

### Charge
Building potential. The system prepares by understanding the project context and user's goal.

- Analyze project structure (from `AGENTS.md`, `README.md`, etc.)
- Decompose the user's goal into a `GoalTree`. This is a regex split on
  `and then` / `then` / `and` / `;` / newline (`ChargePhase.kt:393-397`), not a
  model call — one goal node per clause.
- Persist that tree as the run's goals on the Field's Goal branch when the
  runtime has one ([AMPR-419](https://linear.app/miley/issue/AMPR-419)): one
  `GoalEvent.GoalFormed` per node through the branch's door, under the run id,
  then a `GoalStore` row keyed `<run id>/<node id>`. The tree Flow runs on is
  the one read back from the store. `ArcSession` with a database and the CLI
  wire a branch; the eval Bench does not.
- Spawn the agents defined for this arc: one `SparkBasedAgent` per configured
  role, with the project spark, the role spark and any extra sparks stacked
  (`ChargePhase.kt:404-430`). Each spawn gets a fresh id and is not entered
  in the Subject registry, so there is no identity across runs. Every agent is
  spawned with phase brackets on and phase guidance off (AMPR-441), so the run's
  trace shows its phases while its prompts stay what they are with phases off.

### Flow
Active work. Agents take turns, each turn running perceive → recall → observe → plan → execute.

- Agents take turns in the order the orchestration declares. Only `sequential`
  is implemented — see *Orchestration Types* below.
- Each tick advances the global state
- Runs until the goal tree is marked complete or `maxFlowTicks` is reached
  (default 100). Each tick takes its task from the Arc's current goal since
  [AMPR-395](https://linear.app/miley/issue/AMPR-395)
  (`FlowPhase.taskForCurrentGoal`, `:305-316`) — before that it read the agent's
  own memory cell, which nothing on this path writes, so the goal never arrived.
  One caveat remains: a goal is marked complete on *any* successful outcome,
  with no check that it was met (`FlowPhase.kt:327-346`). With a Goal branch
  wired, each first completion also moves the stored goal to `COMPLETED`
  (`GoalEvent.GoalUpdated`) in the tick that made it; a goal the run never
  meets stays `OPEN` after the run settles.
- Stops early when the transport refuses a model call for a reason no retry can
  help, such as an account out of credit or invalid credentials
  ([AMPR-529](https://linear.app/miley/issue/AMPR-529)). No later step, agent or
  tick runs. Pulse still does, and the run settles as `ArcOutcome.Completed` with
  `success == false`, `TerminationReason.MODEL_REFUSED` and the typed refusal on
  `FlowResult.refusal`. A refusal a retry can help, such as a rate limit, is an
  ordinary failure and Flow keeps ticking.
- Each step of a tick runs inside its PROPEL phase's bracket, entered through
  the agent's own phase manager (AMPR-441), so a run's trace shows Perceive,
  Recall, Observe, Plan and Execute under its run id. Observe is an empty
  bracket: nothing on the Arc path has anything for it to read yet. A tick has
  no Learn step of its own — the Arc's closing phase is Pulse, once per run
  rather than once per tick.

### Pulse
Convergence and delivery. The system evaluates completion and delivers results.

- Check success criteria: goals completed vs. total, and zero failed outcomes.
  "Tests pass" is a heuristic — whether the Arc has an agent whose role is one
  of `qa` / `quality` / `validator` / `test`, and if so whether any outcome
  failed (`PulsePhase.kt:134-139`).
- Deliver artifacts (git commit, create PR) — **not implemented**.
  `PulseResult.commitSha` and `prUrl` are always null and marked "Populated
  externally" (`PulsePhase.kt:108-109`); no caller populates them.
- Capture learnings for future runs: one `Knowledge` entry per successful outcome, stored through
  the producing agent's memory service and tagged with the run id, so the next run's Recall finds
  it (`PulsePhase.kt:207-247`, AMPR-402). Each agent's writes happen inside that agent's LEARN
  bracket (AMPR-441). The write needs a `KnowledgeRepository` on the runtime —
  `ArcSession.create` supplies one when it has a `database`; without it the entries come back
  `Learning.stored = false`. A cancelled or failed run never reaches Pulse and owes a
  `CompletionManifest` instead; one cancelled while Pulse is writing abandons the rest of its
  writes, though the LEARN bracket it was in still closes.

## Built-in Arcs

| Arc | Agents | Use Case |
|-----|--------|----------|
| `startup-saas` | PM → Code → QA | Product development, ticket completion |
| `devops-pipeline` | Planner → Executor → Monitor | Deployments, infrastructure, incidents |
| `research-paper` | Scholar → Writer → Critic | Technical writing, documentation |
| `data-pipeline` | Analyst → Engineer → Validator | ETL, analytics, ML experiments |
| `security-audit` | Scanner → Analyst → Remediator | Vulnerability scanning, compliance |
| `content-creation` | Researcher → Writer → Editor | Marketing, blog posts, docs |

## Usage

An arc can run in two ways:

| | `ampere run` | `--use-arc-phases` |
|---|---|---|
| Runs on | `RunHost`, as a [hosted run](concepts/hosted-run.md) | `AmpereRuntime`: Charge, Flow, Pulse |
| Who works | The first role in `order` plans, and each step runs on the seat the plan names | Every role gets the same task on every tick |
| `order` | Names the host; past that the plan decides | The turn order |
| Role `instructions` | Read | Not read |
| `minimumRung` | Refused | Applied |
| Arc files | `.ampere/arc.yaml`, or `--arc <file>` | Not read; built-in arcs only |
| Dashboard | No | Yes, unless headless |

The phases described above are those of `--use-arc-phases`.

### `ampere run`

```bash
ampere run --goal "Add a health check"                          # .ampere/arc.yaml, else startup-saas
ampere run --goal "Roll out v2" --arc devops-pipeline           # a built-in arc
ampere run --goal "Add a health check" --arc ./my-arc.yaml      # a file
```

It prints each step's seat and outcome, and exits non-zero unless the run succeeded. The seats can
read and write files in the workspace, as far as their role allows. No other tool is wired, so
nothing is built, tested or committed. A role with no model of its own calls the one in the `ai:`
section of `ampere.yaml`, or Claude Sonnet 5 when there is none, directly at its provider.

### `--use-arc-phases`

```bash
ampere --goal "Add a health check" --use-arc-phases             # startup-saas, the default arc
ampere --goal "Roll out v2" --use-arc-phases --arc devops-pipeline
ampere --list-arcs
```

Both flags are needed: without `--use-arc-phases`, `--goal` runs a single code agent and `--arc` has
no effect. The agents call the same model `ampere run` would
([AMPR-551](https://linear.app/miley/issue/AMPR-551)). Every role makes model calls on every tick,
so a run can cost several times what a plain `--goal` does.

### From Kotlin

`ArcRoster.kt` compiles an `ArcConfig` to what a `RunHost` takes
([AMPR-559](https://linear.app/miley/issue/AMPR-559)):

```kotlin
val host = rosterRunHost(createEventApi, agentScope, prompts = arc.rolePrompts())
val run = host.open(
    roster = arc.toRoster(),
    seats = arc.seats(projectDirPath, aiConfiguration, upstreamLlmClient),
    goal = goal,
    tools = tools,
    workspace = workspace,
)
```

Compiling refuses what a hosted run could not honour: an `order` entry that names no role, two
agents with one role, a type other than `sequential`, any `minimumRung`, and a model name no bundled
model has.

For the phases, `AmpereRuntime.create` takes the model as `aiConfiguration` and the transport as
`upstreamLlmClient`. The transport has no default: without one no agent can call a model, every
plan is blank, and Flow runs to `maxFlowTicks`.

### Custom arcs

`ampere run` reads an arc from YAML (see [Configuration Reference](#configuration-reference)). A file
that names a built-in arc is merged over it by `ArcConfigLoader`, so it needs only what differs:

```yaml
name: startup-saas
agents:
  - role: qa
    instructions: Check every public function for a test, and name the ones without.
```

`instructions` are what the role is told first. They are how two roles with the same abilities, as
`code` and `qa` have, come to do different work.

### A model per role
A role can name the model it runs on and the effort its calls ask for
([AMPR-557](https://linear.app/miley/issue/AMPR-557)). Merged over a built-in arc, a role's
`execution` replaces the built-in one whole.

```kotlin
ArcAgentConfig(
    role = "code",
    minimumRung = CapabilityRung.THREE,
    execution = ExecutionAssignment(model = "claude-opus-5-6", effort = EffortLevel.HIGH),
)
```

- `model` is a bundled model's wire name, reached directly at its maker. The run does not start, and
  the error names the role, when no bundled model has that name.
- Under `ampere run` the role runs on that model and nothing routes it elsewhere. A `minimumRung` is
  refused there, so leave it out. The next two points are about `--use-arc-phases`.
- A role that names a model runs on it, and its floor (its own or the arc's, whichever is stricter)
  becomes a check: Charge fails if the model is rated below it or not rated at all. Without a named
  model, a floor still routes the role to the cheapest model that clears it.
- A `cognitiveRelay` passed to the runtime can still route a role's calls elsewhere by its own rules.
- `effort` is `LOW`, `MEDIUM` or `HIGH`. It is sent only to a model that takes an effort from
  Ampere, and a small output cap can lower it. On the bundled route it changes nothing for a Claude
  model yet.

## Orchestration Types

| Type | Behavior | Status |
|------|----------|--------|
| `sequential` | Agents take turns in defined order | Implemented |
| `parallel` | All agents act simultaneously each tick | **Not implemented** |
| `graph` | Custom DAG with dependencies | **Not implemented** |

`FlowPhase.execute` rejects anything but `SEQUENTIAL` up front —
`require(arcConfig.orchestration.type == OrchestrationType.SEQUENTIAL)`
(`FlowPhase.kt:150-152`) — so a `parallel` or `graph` arc config fails the run
rather than degrading to sequential. The per-tick barrier that parallel
execution would need exists but is a deliberate no-op (`FlowPhase.kt:348-354`).

## Configuration Reference

See [`arcs/`](./arcs/) for complete examples of each built-in arc.

Minimal arc configuration:

```yaml
name: my-arc
description: What this arc does

agents:
  - role: agent-role-name
    sparks: []  # Optional extra sparks
    instructions: What this role is told  # Optional; read by `ampere run` only
    execution:  # Optional: this role's own model and effort
      model: claude-opus-5-6
      effort: high

orchestration:
  type: sequential
  order: [agent-role-name]  # Every entry names a role above
```
