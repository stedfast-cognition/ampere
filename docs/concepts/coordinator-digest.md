---
concept: CoordinatorDigestStep
status: experimental
tracked_sources:
  - ampere-core/src/commonMain/kotlin/link/socket/ampere/propel/Delegation.kt
  - ampere-core/src/commonMain/kotlin/link/socket/ampere/agents/domain/event/DelegationEvent.kt
related: [HostedRun, PropelLoop, EventSerialBus, MemoryProvenance]
last_verified: 2026-12-29
---

# CoordinatorDigestStep

## What it is

The anti-lazy-delegation primitive: a coordinator has to write a digest *before* it can
delegate. In a hosted run, a seat with the delegate tool hands work to a **child run** of its
own (AMPR-550), and the tool's arguments are the `CoordinatorDigest`: the problem, the
acceptance criteria, a context summary, the decisions already made and the hand-off contract.
The digest is the whole of what the child is told. Without one, no run opens; the step fails,
and the coordinator does the work itself or plans something else.

What comes back is a `DelegationReport`, folded from the child's record with no model call:
status, what was done, what was found, what is unresolved, where the evidence is, and what it
cost. The parent's later steps read its rendering, at most 1,100 characters, and none of the
child's step results.

## Why it exists

A common failure in multi-agent systems is the *lazy coordinator*: an orchestrator that
re-delegates a task with the prompt it received, having added nothing, multiplying token cost
and creating a chain of agents who each assume someone else has thought about the problem. In
raw event logs each delegation looks reasonable.

The digest is a structural fix:

1. **It forces the coordinator to add something.** If it cannot write one, it cannot delegate.
2. **It says what the child saw.** The digest is the brief, not the original prompt, and it is
   on the record.
3. **It makes thin coordination visible.** A thin digest is there to read, on `Delegated`.

## Where it lives

- `propel/Delegation.kt`: `CoordinatorDigest`, `DelegationReport`, `Delegation` (everything about
  the child that is the consumer's), `delegateTool(id, host, delegation)`, and the internal
  `DelegationScope` / `DelegationLineage` context elements.
- `agents/domain/event/DelegationEvent.kt`: `Delegated(childRunId, digest, …)` and
  `Returned(childRunId, report)`. `Delegated` carries the digest whole, so there is no separate
  `CoordinatorDigestEvent`.
- `propel/RunHost.kt`: `settleDelegation(runId, child)`, for a parent held on its child.
- `propel/Breaker.kt`: a run's spend with its children's added.

How a child run behaves as a run (its quotas, holds, depth and record) is invariant 37 of
[HostedRun](hosted-run.md).

## Implementation gap

| Target shape | Current state |
|---|---|
| Digests become `Knowledge` when the run closes, so a later RECALL can say how a coordinator briefed a similar task. | Not built. A digest is on the record, in `Delegated`, and in no Knowledge store. |
| The rule covers every delegation. | Hosted runs only. The Arc path has no delegate tool. |

## Invariants

- **No delegation without a digest.** The delegate tool checks it at dispatch. A call with a part
  missing or blank, or with no acceptance criterion, opens no run. `decisions` may be empty, but
  the call has to say so.
- **Digests are emitted, whole, before the child opens.** `Delegated` is published through the
  delegating seat's door under the parent's run id. If it cannot be written, no child opens: the
  child cap and the parent's quotas are counted from it.
- **Digests are structured.** Five named fields. Free text is the pattern this prevents.
- **The model supplies the digest and nothing else.** Roster, seats, tools, policy, depth, cap and
  workspace are the consumer's `Delegation`, and a child gets nothing it does not name.
- **A digest reaches the child's prompts inside a data block.** It is model-written and may quote
  outside content, so the child's goal is Ampere's own instruction with the digest delimited.
- **A report is folded, not written, and is cut field by field.** `unresolved` and `evidence`
  arrive however long the rest is. `Returned` carries it uncut.

## Common operations

- **Let a seat delegate**: build a `Delegation` (or `Delegation.of(...)` from Swift), pass
  `delegateTool("research", host, delegation)` with the run's tools, and name `"research"` in that
  seat's `RoleConfig.tools`.
- **Find what a run delegated**: `getRunEvents(runId)`, then its `DelegationEvent`s. A `Delegated`
  with no `Returned` is running, held, or was cancelled with its parent.
- **Finish a held delegation**: resume the child, run and close it, pass its `RunResult` to
  `RunHost.settleDelegation(parentRunId, result)`, and resume the parent with the answer.

## Anti-patterns

- **Skipping the digest "because the sub-agent will figure it out".** This is the pattern itself.
- **Free-form prose digests.** The schema is the point.
- **Re-using the original request as the digest.** It adds nothing. The schema says so to the
  planner, but nothing checks it.
- **Making this a convention rather than a dispatch-time check.** Conventions decay.
- **Handing the child's step results to the parent.** The report exists so that the parent's
  context does not grow with its child's.
