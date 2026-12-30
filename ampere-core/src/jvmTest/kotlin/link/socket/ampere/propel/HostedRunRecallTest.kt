package link.socket.ampere.propel

import com.aallam.openai.api.chat.ChatRole
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import link.socket.ampere.agents.domain.cognition.Spark
import link.socket.ampere.agents.domain.cognition.sparks.CognitivePhase
import link.socket.ampere.agents.domain.event.Event
import link.socket.ampere.agents.domain.event.MemoryEvent
import link.socket.ampere.agents.domain.event.ProviderCallStartedEvent
import link.socket.ampere.agents.domain.knowledge.Knowledge
import link.socket.ampere.agents.domain.knowledge.KnowledgeRepositoryImpl
import link.socket.ampere.agents.domain.knowledge.KnowledgeType
import link.socket.ampere.agents.domain.memory.MemoryContext
import link.socket.ampere.agents.domain.memory.MemoryTaskTypes
import link.socket.ampere.agents.domain.outcome.OutcomeMemoryRepositoryImpl
import link.socket.ampere.agents.events.InMemoryEventDoor
import link.socket.ampere.data.DEFAULT_JSON
import link.socket.ampere.db.events.EventStore
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.memory.MemoryStore
import link.socket.ampere.memory.RecallSource
import link.socket.ampere.memory.Recalled
import link.socket.ampere.memory.memoryStoreOf
import link.socket.ampere.roster.PromptRef
import link.socket.ampere.roster.RoleConfig
import link.socket.ampere.roster.RoleId
import link.socket.ampere.roster.RosterConfig

/**
 * Task 3 of AMPR-394: what a hosted run's RECALL finds, and where it goes.
 *
 * Driven through the production wiring like [HostedRunTest] — real doors onto one
 * store, real phase services behind a counting fake transport — because the claim
 * under test is about a prompt a model is actually sent and an event a store actually
 * holds, not about a renderer in isolation.
 *
 * `runBlocking`, not `runTest`: a door's publish hops to the IO dispatcher and a
 * virtual clock walks straight past it.
 */
class HostedRunRecallTest {

    private lateinit var scope: CoroutineScope
    private lateinit var door: InMemoryEventDoor.Handle
    private lateinit var store: MemoryStore

    /** The doer's own store, on a database of its own: nothing in [store] is in it. */
    private lateinit var doerDoor: InMemoryEventDoor.Handle
    private lateinit var doerStore: MemoryStore

    @BeforeTest
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        door = InMemoryEventDoor.open(agentId = SDK_ID, scope = scope)
        store = storeOn(door)
        doerDoor = InMemoryEventDoor.open(agentId = "$SDK_ID-doer", scope = scope)
        doerStore = storeOn(doerDoor)
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        door.close()
        doerDoor.close()
    }

    /**
     * The headline claim: both halves of RECALL reach the model, and one event says so.
     *
     * The corpus returns four items against a per-source limit of three, so this also
     * pins which three — the source's own first three, not the three that happen to
     * score highest once Ampere's incomparable relevance numbers are mixed in.
     */
    @Test
    fun `a memory entry and a corpus hit both reach the think prompt and the one KnowledgeRecalled`() =
        runBlocking<Unit> {
            storeMemory(approach = MEMORY_APPROACH, learnings = MEMORY_LEARNINGS)
            val corpus = FakeCorpus(
                Recalled(id = "doc-1", title = DOC_TITLE, text = DOC_TEXT, score = 0.9, sourceId = DOC_SOURCE),
                Recalled(id = "doc-2", title = "Second note", text = "also saved", score = 0.5),
                Recalled(id = "doc-3", title = "Third note", text = "also saved", score = 0.4),
                Recalled(id = "doc-4", title = DROPPED_TITLE, text = "past the limit", score = 0.3),
            )

            val host = planningSeat()
            val doer = seat(DOER_ID, DOER_ROLE) { "thought about it" }
            val run = openRun(host, doer, RunPolicy(recall = RecallPolicy(sources = listOf(corpus))))
            run.execute()
            run.close()

            // --- the source was asked the run's question, once -----------------------
            val asked = assertNotNull(corpus.calls.singleOrNull(), "one run asks a source once")
            assertEquals(GOAL_TEXT, asked.intent, "the intent is what the run is for")
            assertEquals(setOf(SCOPE), asked.scopes, "scoped by the seat's declared scopes")
            assertEquals(3, asked.limit, "the default per-source limit")

            // --- both halves are in the host's PLAN prompt ---------------------------
            val section = recalledSection(assertNotNull(host.planPrompt(), "the host planned"))
            assertTrue(section.contains(MEMORY_APPROACH), "the memory entry's approach: $section")
            assertTrue(section.contains(MEMORY_LEARNINGS), "and its learnings: $section")
            assertTrue(section.contains(DOC_TITLE), "the corpus item's title: $section")
            assertTrue(section.contains(DOC_TEXT), "and its text: $section")
            assertTrue(
                !section.contains(DROPPED_TITLE),
                "the fourth item was past the per-source limit: $section",
            )
            assertTrue(
                section.contains("never repeat it back"),
                "the section tells the model what to do with it: $section",
            )

            // --- and in every other seat's, which is where a step is answered --------
            val doerPrompt = assertNotNull(doer.transport.prompts.firstOrNull(), "the doer thought")
            assertTrue(
                recalledSection(doerPrompt).contains(DOC_TITLE),
                "the seat that ran the step was told what the run recalled: $doerPrompt",
            )

            // --- one event, summarising both ----------------------------------------
            val recalls = rows(run.runId).mapNotNull { decode(it) as? MemoryEvent.KnowledgeRecalled }
            val event = assertNotNull(
                recalls.singleOrNull(),
                "one KnowledgeRecalled for the phase, not one per half; got ${recalls.size}",
            )
            assertEquals(HOST_ID, event.eventSource.getIdentifier(), "published through the host's door")
            assertEquals(run.runId, event.runId)
            assertEquals(4, event.resultsFound, "one memory entry and three of the four corpus items")
            assertEquals(setOf(SCOPE), event.context.tags, "the scopes are the query's tags")
            assertEquals(MemoryTaskTypes.GENERIC, event.context.taskType, "the bucket LEARN also files under")
            assertTrue(
                event.retrievedKnowledge.any { it.approach == MEMORY_APPROACH },
                "the memory half is summarised: ${event.retrievedKnowledge}",
            )
            val corpusSummary = assertNotNull(
                event.retrievedKnowledge.firstOrNull { it.approach == DOC_TITLE },
                "the corpus half is summarised: ${event.retrievedKnowledge}",
            )
            assertEquals(
                KnowledgeType.FROM_TASK,
                corpusSummary.knowledgeType,
                "a corpus item is typed FROM_TASK, which is how a reader tells the halves apart",
            )
            assertEquals(DOC_SOURCE, corpusSummary.sourceId, "and carries the document it came out of")
            assertTrue(
                event.topKnowledgeIds.containsAll(listOf("doc-1", "doc-2", "doc-3")),
                "the ids of both halves: ${event.topKnowledgeIds}",
            )

            // --- nothing recalled was stored ----------------------------------------
            assertTrue(
                store.knowledge.findKnowledgeByType(KnowledgeType.FROM_TASK, limit = 10)
                    .getOrThrow()
                    .none { it.approach == DOC_TITLE },
                "a recalled document stays the consumer's; FROM_TASK is a label, not a write",
            )
        }

    /**
     * AMPR-527: each recalled entry is in the PLAN call once, in the system message.
     *
     * Two cycles, because the section is set once by RECALL and the planner is asked again:
     * a later PLAN that forgot the section was there would bring the second copy back.
     */
    @Test
    fun `every PLAN call carries each recalled entry once and in the system message`() = runBlocking<Unit> {
        storeMemory(approach = MEMORY_APPROACH, learnings = MEMORY_LEARNINGS)
        val corpus = FakeCorpus(Recalled(id = "doc-1", title = DOC_TITLE, text = DOC_TEXT, score = 0.9))
        val host = planningSeat()
        val doer = seat(DOER_ID, DOER_ROLE) { "thought about it" }
        val run = openRun(host, doer, RunPolicy(cycles = 2, recall = RecallPolicy(sources = listOf(corpus))))
        run.execute()
        run.close()

        val plans = host.planCalls()
        assertEquals(2, plans.size, "one PLAN call per cycle")
        plans.forEachIndexed { index, (system, user) ->
            listOf(MEMORY_APPROACH, MEMORY_LEARNINGS, DOC_TITLE, DOC_TEXT).forEach { recalled ->
                assertEquals(1, system.split(recalled).size - 1, "cycle ${index + 1}, '$recalled' in: $system")
                assertFalse(recalled in user, "cycle ${index + 1}, '$recalled' is also in: $user")
            }
            assertFalse(KNOWLEDGE_BLOCK in user, "cycle ${index + 1} has no knowledge block: $user")
        }
    }

    /**
     * AMPR-527: a section holding only a corpus is still a section, so the planner does not
     * say beside it that there is no past knowledge.
     */
    @Test
    fun `a run that recalled from its corpus alone is not told it has no past knowledge`() = runBlocking<Unit> {
        val corpus = FakeCorpus(Recalled(id = "doc-1", title = DOC_TITLE, text = DOC_TEXT, score = 0.9))
        val host = planningSeat()
        val doer = seat(DOER_ID, DOER_ROLE) { "thought about it" }
        val run = openRun(host, doer, RunPolicy(recall = RecallPolicy(sources = listOf(corpus))))
        run.execute()
        run.close()

        val (system, user) = host.planCalls().single()
        assertTrue(DOC_TITLE in recalledSection(system), "the corpus item is in the section: $system")
        assertFalse(KNOWLEDGE_BLOCK in user, "and nothing in the call contradicts it: $user")
    }

    /**
     * A run that recalled nothing renders no heading.
     *
     * The event still goes out: "entered and found nothing" and "skipped" are different
     * facts about a phase, and only the first one is true here.
     */
    @Test
    fun `a run with no hits renders no section`() = runBlocking<Unit> {
        val host = planningSeat(scopes = emptySet())
        val doer = seat(DOER_ID, DOER_ROLE) { "thought about it" }

        val run = openRun(host, doer)
        run.execute()
        run.close()

        val planPrompt = assertNotNull(host.planPrompt(), "the host planned")
        assertTrue(
            !planPrompt.contains(RECALLED_HEADING),
            "an empty recall has no section to render: $planPrompt",
        )
        assertTrue(
            host.transport.prompts.none { it.contains(RECALLED_HEADING) },
            "nor does any other call of the run",
        )
        assertTrue(
            planPrompt.contains("$KNOWLEDGE_BLOCK\nNo relevant past knowledge available.\n\n"),
            "and the planner is told so, as before AMPR-527: $planPrompt",
        )
        val recalls = rows(run.runId).mapNotNull { decode(it) as? MemoryEvent.KnowledgeRecalled }
        assertEquals(0, assertNotNull(recalls.singleOrNull()).resultsFound, "the phase still reports")
    }

    /**
     * AMPR-524: a seat's own prompt is the same bytes on every call of a run that recalled.
     *
     * PERCEIVE runs before RECALL, so this is the case that used to rewrite the whole seat:
     * the section arrived at character 0 between one call and the next. The spark behind the
     * charter carries a `## When Planning` section, which used to move whatever followed it.
     */
    @Test
    fun `what a run recalls and the phase it is in leave the front of the seat's prompt alone`() =
        runBlocking<Unit> {
            val corpus = FakeCorpus(Recalled(id = "doc-1", title = DOC_TITLE, text = DOC_TEXT, score = 0.9))
            val host = planningSeat(
                sparks = listOf(
                    Spark.fromMarkdown("Role:Uploads", "$ROLE_BODY\n\n## When Planning\n\n$ROLE_PLAN_RULE"),
                    Spark.fromMarkdown("Consumer:last", LAST_BODY),
                ),
            )
            val doer = seat(DOER_ID, DOER_ROLE) { "thought about it" }
            val run = openRun(host, doer, RunPolicy(recall = RecallPolicy(sources = listOf(corpus))))
            run.execute()
            run.close()

            val systems = host.transport.requests.map { request ->
                request.messages.first { it.role == ChatRole.System }.content.orEmpty()
            }
            assertTrue(systems.any { RECALLED_HEADING !in it }, "a call before RECALL: PERCEIVE's")
            assertTrue(systems.any { RECALLED_HEADING in it }, "and one after it: PLAN's")

            val fronts = systems.map { it.substringBefore(LAST_BODY, missingDelimiterValue = "") }
            val front = fronts.first()
            assertEquals(setOf(front), fronts.toSet(), "one front for every call of the seat")

            val charter = front.indexOf("You are the ${HOST_ROLE.value} of this run.")
            assertTrue(charter in 0 until front.indexOf(ROLE_BODY), "the charter precedes the role spark: $front")

            val plan = systems.first { ROLE_PLAN_RULE in it }
            assertTrue(plan.indexOf(LAST_BODY) < plan.indexOf(RECALLED_HEADING), "recall follows the seat: $plan")
            assertTrue(
                plan.indexOf(RECALLED_HEADING) < plan.indexOf("### When Planning (Role:Uploads)"),
                "and the phase's rules follow recall: $plan",
            )
        }

    /**
     * AMPR-525: the transport is told where that front ends, so it does not look for it.
     *
     * The host takes the plan's step as well, so its calls span PERCEIVE, PLAN and EXECUTE,
     * and LEARN is left to the model for the fourth.
     */
    @Test
    fun `every call of a run tells the transport one stable part whatever the phase`() = runBlocking<Unit> {
        val corpus = FakeCorpus(Recalled(id = "doc-1", title = DOC_TITLE, text = DOC_TEXT, score = 0.9))
        val host = seat(
            id = HOST_ID,
            role = HOST_ROLE,
            scopes = setOf(SCOPE),
            sparks = listOf(Spark.fromMarkdown("Role:Uploads", "$ROLE_BODY\n\n## When Planning\n\n$ROLE_PLAN_RULE")),
        ) { planJson(planStep("Think about the retry policy", null, HOST_ROLE.value)) }
        val doer = seat(DOER_ID, DOER_ROLE) { "thought about it" }
        val policy = RunPolicy(recall = RecallPolicy(sources = listOf(corpus)), learn = LearnPolicy.ModelBacked)
        val run = openRun(host, doer, policy)
        run.execute()
        run.close()

        val phases = rows(run.runId).mapNotNull { (decode(it) as? ProviderCallStartedEvent)?.cognitivePhase }
        assertEquals(
            setOf(CognitivePhase.PERCEIVE, CognitivePhase.PLAN, CognitivePhase.EXECUTE, CognitivePhase.LEARN),
            phases.toSet(),
            "the seat called a model in every phase that has a call to make",
        )

        val told = host.transport.systemPrompts
        assertEquals(phases.size, told.size, "every call carried a boundary")
        val stable = told.first().stable
        assertEquals(setOf(stable), told.map { it.stable }.toSet(), "one stable part for the whole run")
        assertTrue(ROLE_BODY in stable, "it holds the seat: $stable")
        assertTrue(RECALLED_HEADING !in stable && ROLE_PLAN_RULE !in stable, "and nothing that changes: $stable")
        assertTrue(told.any { RECALLED_HEADING in it.changing } && told.any { ROLE_PLAN_RULE in it.changing })

        val sent = host.transport.requests.map { request ->
            request.messages.first { it.role == ChatRole.System }.content.orEmpty()
        }
        assertEquals(sent, told.map { it.text }, "the parts join to exactly what was sent")
    }

    /** Scopes are what makes a corpus query a recall, so without them there is none. */
    @Test
    fun `a seat with no scopes recalls from memory only`() = runBlocking<Unit> {
        storeMemory(approach = MEMORY_APPROACH, learnings = MEMORY_LEARNINGS)
        val corpus = FakeCorpus(Recalled(id = "doc-1", title = DOC_TITLE, text = DOC_TEXT, score = 0.9))

        val host = planningSeat(scopes = emptySet())
        val doer = seat(DOER_ID, DOER_ROLE) { "thought about it" }
        val run = openRun(host, doer, RunPolicy(recall = RecallPolicy(sources = listOf(corpus))))
        run.execute()
        run.close()

        assertTrue(corpus.calls.isEmpty(), "an unscoped corpus query is a request for the whole corpus")
        val section = recalledSection(assertNotNull(host.planPrompt(), "the host planned"))
        assertTrue(section.contains(MEMORY_APPROACH), "memory still recalls: $section")
        assertTrue(!section.contains(DOC_TITLE))
    }

    @Test
    fun `the clip lengths are honoured`() = runBlocking<Unit> {
        storeMemory(approach = LONG_APPROACH, learnings = LONG_LEARNINGS)
        val corpus = FakeCorpus(
            Recalled(id = "doc-1", title = LONG_TITLE, text = LONG_TEXT, score = 0.9),
        )

        val host = planningSeat()
        val doer = seat(DOER_ID, DOER_ROLE) { "thought about it" }
        val run = openRun(
            host,
            doer,
            RunPolicy(recall = RecallPolicy(sources = listOf(corpus), titleClip = 12, textClip = 20)),
        )
        run.execute()
        run.close()

        val section = recalledSection(assertNotNull(host.planPrompt(), "the host planned"))
        listOf(LONG_APPROACH to 12, LONG_TITLE to 12, LONG_LEARNINGS to 20, LONG_TEXT to 20)
            .forEach { (text, clip) ->
                val oneLine = text.replace(Regex("""\s+"""), " ")
                assertTrue(
                    section.contains(oneLine.take(clip) + "…"),
                    "'${oneLine.take(clip)}…' should be in the section: $section",
                )
                assertTrue(
                    !section.contains(oneLine.take(clip + 1)),
                    "and nothing past $clip characters of it: $section",
                )
            }
        assertEquals(
            2,
            section.lines().count { it.startsWith("- ") },
            "one line per item, however many newlines the item had: $section",
        )
    }

    /**
     * AMPR-457: what RECALL searches for is the consumer's, not the goal's.
     *
     * Same goal, two queries: PLAN plans for the same text in both, and the one event each
     * run publishes says what that run actually searched with.
     */
    @Test
    fun `two runs with one goal and different queries search for different things`() = runBlocking<Unit> {
        val queries = listOf("a photo of a receipt", "a screenshot of a recipe")
        val contexts = queries.map { query ->
            val corpus = FakeCorpus()
            val run = openRun(
                planningSeat(),
                seat(DOER_ID, DOER_ROLE) { "thought about it" },
                RunPolicy(recall = RecallPolicy(sources = listOf(corpus), query = query)),
            )
            run.execute()
            run.close()

            assertEquals(listOf(query), corpus.calls.map { it.intent }, "the source is asked the query, not the goal")
            val recalls = rows(run.runId).mapNotNull { decode(it) as? MemoryEvent.KnowledgeRecalled }
            assertNotNull(recalls.singleOrNull(), "one KnowledgeRecalled per run").context
        }

        assertEquals(queries, contexts.map { it.description }, "each event carries the query its run searched with")
        contexts.forEach { context ->
            assertEquals(MemoryTaskTypes.GENERIC, context.taskType, "a null task type keeps the goal's bucket")
            assertEquals(setOf(SCOPE), context.tags, "and the scopes are still the tags")
        }
    }

    /**
     * AMPR-457: an empty query searches nothing, and the task type is the scope.
     *
     * The entry under the consumer's task type carries none of the seat's scopes and none of
     * the goal's words, so only the task-type strategy can find it. The one under `GENERIC`
     * repeats the goal word for word, so a run that searched with the goal — or kept the
     * goal's bucket — would have found it.
     */
    @Test
    fun `an empty query asks no source and recalls by task type alone`() = runBlocking<Unit> {
        storeMemory(
            approach = MEMORY_APPROACH,
            learnings = MEMORY_LEARNINGS,
            taskType = ARC_TASK_TYPE,
            tags = emptyList(),
        )
        storeMemory(approach = GOAL_TEXT, learnings = GOAL_TEXT, tags = emptyList())
        val corpus = FakeCorpus(Recalled(id = "doc-1", title = DOC_TITLE, text = DOC_TEXT, score = 0.9))

        val host = planningSeat()
        val doer = seat(DOER_ID, DOER_ROLE) { "thought about it" }
        val run = openRun(
            host,
            doer,
            RunPolicy(recall = RecallPolicy(sources = listOf(corpus), query = "", taskType = ARC_TASK_TYPE)),
        )
        run.execute()
        run.close()

        assertTrue(corpus.calls.isEmpty(), "a source asked with no intent is asked for everything")

        val recalls = rows(run.runId).mapNotNull { decode(it) as? MemoryEvent.KnowledgeRecalled }
        val event = assertNotNull(recalls.singleOrNull(), "one KnowledgeRecalled for the phase")
        assertEquals(
            MemoryContext(taskType = ARC_TASK_TYPE, tags = setOf(SCOPE), description = ""),
            event.context,
            "the event carries the context RECALL ran with",
        )
        assertEquals(
            listOf(MEMORY_APPROACH),
            event.retrievedKnowledge.map { it.approach },
            "only the entry filed under the task type: ${event.retrievedKnowledge}",
        )

        val section = recalledSection(assertNotNull(host.planPrompt(), "the host planned"))
        assertTrue(section.contains(MEMORY_APPROACH), "the task type's entry reaches the prompt: $section")
        assertTrue(!section.contains(DOC_TITLE), "and no corpus item does: $section")
    }

    /** AMPR-457: the default policy asks exactly the question it asked before the two fields existed. */
    @Test
    fun `the default policy recalls with the goal's context`() = runBlocking<Unit> {
        val corpus = FakeCorpus()
        val run = openRun(
            planningSeat(),
            seat(DOER_ID, DOER_ROLE) { "thought about it" },
            RunPolicy(recall = RecallPolicy(sources = listOf(corpus))),
        )
        run.execute()
        run.close()

        assertEquals(listOf(GOAL_TEXT), corpus.calls.map { it.intent })
        val recalls = rows(run.runId).mapNotNull { decode(it) as? MemoryEvent.KnowledgeRecalled }
        assertEquals(
            MemoryContext(taskType = MemoryTaskTypes.GENERIC, tags = setOf(SCOPE), description = GOAL_TEXT),
            assertNotNull(recalls.singleOrNull()).context,
        )
    }

    @Test
    fun `a blank task type is refused`() {
        assertFailsWith<IllegalArgumentException> { RecallPolicy(taskType = " ") }
    }

    // ========================================================================
    // AMPR-533: whose recall each seat is told
    // ========================================================================

    /**
     * Two seats, each with its own store and its own scopes, and a corpus that answers by
     * scope: every seat's EXECUTE call carries what that seat recalled and nothing else.
     */
    @Test
    fun `under Own each seat is told what its own memory and scopes return`() = runBlocking<Unit> {
        storeMemory(approach = MEMORY_APPROACH, learnings = MEMORY_LEARNINGS)
        storeMemory(DOER_APPROACH, DOER_LEARNINGS, tags = listOf(DOER_SCOPE), into = doerStore)
        val corpus = ScopedCorpus()

        val host = bothSeatsThinkSeat()
        val doer = doerSeat()
        val run = openRun(
            host,
            doer,
            RunPolicy(recall = RecallPolicy(sources = listOf(corpus), seats = SeatRecall.Own)),
        )
        run.execute()
        run.close()

        assertEquals(
            listOf(Ask(GOAL_TEXT, setOf(SCOPE), 3), Ask(GOAL_TEXT, setOf(DOER_SCOPE), 3)),
            corpus.calls,
            "one ask per seat with scopes, each under that seat's own",
        )

        val hostsOwn = listOf(MEMORY_APPROACH, MEMORY_LEARNINGS, corpusTitle(SCOPE))
        val doersOwn = listOf(DOER_APPROACH, DOER_LEARNINGS, corpusTitle(DOER_SCOPE))
        fun assertToldOnly(call: String, prompt: String, own: List<String>, others: List<String>) {
            val section = recalledSection(prompt)
            own.forEach { assertTrue(it in section, "$call carries '$it': $section") }
            others.forEach { assertFalse(it in prompt, "$call does not carry '$it': $prompt") }
        }
        assertToldOnly("PLAN", assertNotNull(host.planPrompt()), hostsOwn, doersOwn)
        assertToldOnly("the host's EXECUTE", host.transport.prompts.last(), hostsOwn, doersOwn)
        assertToldOnly("the doer's EXECUTE", doer.transport.prompts.single(), doersOwn, hostsOwn)

        val recalls = recalls(run.runId)
        assertEquals(
            listOf(HOST_ID, DOER_ID),
            recalls.map { it.eventSource.getIdentifier() },
            "one KnowledgeRecalled per seat, each through its own door",
        )
        assertEquals(listOf(setOf(SCOPE), setOf(DOER_SCOPE)), recalls.map { it.context.tags })
        assertEquals(
            listOf(setOf(MEMORY_APPROACH, corpusTitle(SCOPE)), setOf(DOER_APPROACH, corpusTitle(DOER_SCOPE))),
            recalls.map { event -> event.retrievedKnowledge.map { it.approach }.toSet() },
        )
    }

    /** The same two seats with the field unset: the host's recall is the run's, as before. */
    @Test
    fun `by default every seat is told what the host recalled`() = runBlocking<Unit> {
        storeMemory(approach = MEMORY_APPROACH, learnings = MEMORY_LEARNINGS)
        storeMemory(DOER_APPROACH, DOER_LEARNINGS, tags = listOf(DOER_SCOPE), into = doerStore)
        val corpus = ScopedCorpus()

        val host = planningSeat()
        val doer = doerSeat()
        val run = openRun(host, doer, RunPolicy(recall = RecallPolicy(sources = listOf(corpus))))
        run.execute()
        run.close()

        assertEquals(listOf(setOf(SCOPE)), corpus.calls.map { it.scopes }, "only the host's scopes are read")
        val hostSection = recalledSection(assertNotNull(host.planPrompt()))
        assertTrue(MEMORY_APPROACH in hostSection && corpusTitle(SCOPE) in hostSection, hostSection)
        assertFalse(DOER_APPROACH in hostSection, hostSection)
        assertEquals(hostSection, recalledSection(doer.transport.prompts.single()), "one section, on both seats")
        assertEquals(listOf(HOST_ID), recalls(run.runId).map { it.eventSource.getIdentifier() })
    }

    /** AMPR-524 holds per seat: whose recall it is changes only what follows the seat. */
    @Test
    fun `whose recall a seat is told leaves the stable part of its prompt alone`() = runBlocking<Unit> {
        storeMemory(approach = MEMORY_APPROACH, learnings = MEMORY_LEARNINGS)
        storeMemory(DOER_APPROACH, DOER_LEARNINGS, tags = listOf(DOER_SCOPE), into = doerStore)

        val told = SeatRecall.entries.map { seats ->
            val doer = doerSeat()
            val run = openRun(planningSeat(), doer, RunPolicy(recall = RecallPolicy(seats = seats)))
            run.execute()
            run.close()
            doer.transport.systemPrompts.single()
        }

        assertEquals(1, told.map { it.stable }.toSet().size, "one stable part under both")
        assertTrue(told.all { RECALLED_HEADING in it.changing && RECALLED_HEADING !in it.stable })
        assertEquals(2, told.map { it.changing }.toSet().size, "and a different recall behind it")
    }

    @Test
    fun `under Own a seat with neither memory nor scopes recalls nothing and is told nothing`() =
        runBlocking<Unit> {
            storeMemory(approach = MEMORY_APPROACH, learnings = MEMORY_LEARNINGS)
            val corpus = ScopedCorpus()
            val host = planningSeat()
            val doer = seat(DOER_ID, DOER_ROLE, memory = null) { "thought about it" }
            val run = openRun(
                host,
                doer,
                RunPolicy(recall = RecallPolicy(sources = listOf(corpus), seats = SeatRecall.Own)),
            )
            run.execute()
            run.close()

            assertEquals(listOf(setOf(SCOPE)), corpus.calls.map { it.scopes }, "nothing is asked for the doer")
            assertFalse(RECALLED_HEADING in doer.transport.prompts.single(), "not even the host's section")
            assertTrue(MEMORY_APPROACH in recalledSection(assertNotNull(host.planPrompt())))
            assertEquals(listOf(HOST_ID), recalls(run.runId).map { it.eventSource.getIdentifier() })
        }

    /** Scopes ask the sources and a store is read, and a seat may have either without the other. */
    @Test
    fun `under Own a source is asked only for the seats that have scopes`() = runBlocking<Unit> {
        storeMemory(DOER_APPROACH, DOER_LEARNINGS, tags = emptyList(), into = doerStore)
        val scopesOnly = seat(DOER_ID, DOER_ROLE, scopes = setOf(DOER_SCOPE), memory = null) { "thought" }
        val memoryOnly = seat(DOER_ID, DOER_ROLE, memory = doerStore) { "thought" }

        val asked = listOf(scopesOnly, memoryOnly).map { doer ->
            val corpus = ScopedCorpus()
            val run = openRun(
                planningSeat(),
                doer,
                RunPolicy(recall = RecallPolicy(sources = listOf(corpus), seats = SeatRecall.Own)),
            )
            run.execute()
            run.close()
            assertEquals(listOf(HOST_ID, DOER_ID), recalls(run.runId).map { it.eventSource.getIdentifier() })
            corpus.calls.map { it.scopes }
        }

        assertEquals(listOf(listOf(setOf(SCOPE), setOf(DOER_SCOPE)), listOf(setOf(SCOPE))), asked)
        val fromCorpus = recalledSection(scopesOnly.transport.prompts.single())
        assertTrue(corpusTitle(DOER_SCOPE) in fromCorpus && DOER_APPROACH !in fromCorpus, fromCorpus)
        val fromMemory = recalledSection(memoryOnly.transport.prompts.single())
        assertTrue(DOER_APPROACH in fromMemory && "Notes on" !in fromMemory, fromMemory)
    }

    /**
     * A host that recalled nothing plans as one that recalled nothing, whatever another seat
     * found — but the run has put outside content on a prompt, and says so from the start.
     */
    @Test
    fun `under Own another seat's recall raises readExternalContent and does not reach PLAN`() =
        runBlocking<Unit> {
            storeMemory(DOER_APPROACH, DOER_LEARNINGS, tags = listOf(DOER_SCOPE), into = doerStore)
            val host = planningSeat(scopes = emptySet())
            val run = openRun(host, doerSeat(), RunPolicy(recall = RecallPolicy(seats = SeatRecall.Own)))
            assertTrue(run.readExternalContent, "up before anything ran")
            run.execute()
            run.close()

            val plan = assertNotNull(host.planPrompt())
            assertFalse(RECALLED_HEADING in plan, plan)
            assertTrue("$KNOWLEDGE_BLOCK\nNo relevant past knowledge available." in plan, plan)
            assertEquals(listOf(0, 1), recalls(run.runId).map { it.resultsFound }, "the host looked and found nothing")
        }

    // ========================================================================
    // Fixture
    // ========================================================================

    /** A [RecallSource] that answers the same items and records what it was asked. */
    private class FakeCorpus(private vararg val items: Recalled) : RecallSource {

        val calls: MutableList<Ask> = CopyOnWriteArrayList()

        override suspend fun recall(intent: String, scopes: Set<String>, limit: Int): List<Recalled> {
            calls += Ask(intent, scopes, limit)
            return items.toList()
        }
    }

    /** A [RecallSource] whose one item names the scopes it was asked under. */
    private class ScopedCorpus : RecallSource {

        val calls: MutableList<Ask> = CopyOnWriteArrayList()

        override suspend fun recall(intent: String, scopes: Set<String>, limit: Int): List<Recalled> {
            calls += Ask(intent, scopes, limit)
            val title = corpusTitle(scopes.single())
            return listOf(Recalled(id = title, title = title, text = "saved", score = 0.5))
        }
    }

    private data class Ask(val intent: String, val scopes: Set<String>, val limit: Int)

    private class Seat(
        val descriptor: HostedAgent,
        val transport: CountingUpstreamLlmClient,
    ) {
        /** The PLAN call's prompt, told by the schema its own prompt asks for. */
        fun planPrompt(): String? = transport.prompts.firstOrNull { it.contains("\"steps\"") }

        /** Every PLAN call in order, as its system message and its user message. */
        fun planCalls(): List<Pair<String, String>> = transport.requests
            .map { request ->
                fun textOf(role: ChatRole) =
                    request.messages.filter { it.role == role }.joinToString("\n") { it.content.orEmpty() }
                textOf(ChatRole.System) to textOf(ChatRole.User)
            }
            .filter { (_, user) -> "\"steps\"" in user }
    }

    /** The host seat: plans one tool-less step for the doer, so both seats think. */
    private fun planningSeat(
        scopes: Set<String> = setOf(SCOPE),
        sparks: List<Spark> = emptyList(),
    ): Seat =
        seat(HOST_ID, HOST_ROLE, scopes, sparks) {
            planJson(planStep("Think about the retry policy", null, DOER_ROLE.value))
        }

    /** The host seat, planning one tool-less step for itself after the doer's: both seats EXECUTE. */
    private fun bothSeatsThinkSeat(): Seat = seat(HOST_ID, HOST_ROLE, setOf(SCOPE)) {
        planJson(
            planStep("Think about the retry policy", null, DOER_ROLE.value),
            planStep("Think about the upload", null, HOST_ROLE.value),
        )
    }

    /** The doer with a store and a scope of its own. */
    private fun doerSeat(): Seat =
        seat(DOER_ID, DOER_ROLE, scopes = setOf(DOER_SCOPE), memory = doerStore) { "thought about it" }

    private fun storeOn(handle: InMemoryEventDoor.Handle): MemoryStore = memoryStoreOf(
        knowledge = KnowledgeRepositoryImpl(handle.database, handle.driver),
        outcomes = OutcomeMemoryRepositoryImpl(handle.database),
    )

    private fun seat(
        id: String,
        role: RoleId,
        scopes: Set<String> = emptySet(),
        sparks: List<Spark> = emptyList(),
        memory: MemoryStore? = store,
        answering: () -> String,
    ): Seat {
        val transport = CountingUpstreamLlmClient(
            if (role == HOST_ROLE) hostAnswers(answering) else fixedAnswer(answering),
        )
        return Seat(
            descriptor = HostedAgent(
                id = id,
                role = role,
                sparks = sparks,
                charter = "You are the ${role.value} of this run.",
                aiConfiguration = AI_CONFIGURATION,
                upstreamLlmClient = transport,
                memory = memory,
                recallScopes = scopes,
            ),
            transport = transport,
        )
    }

    private suspend fun openRun(
        host: Seat,
        doer: Seat,
        policy: RunPolicy = RunPolicy(),
    ): HostedRun = rosterRunHost(createEventApi = door::doorFor, agentScope = scope).open(
        roster = RosterConfig(
            host = HOST_ROLE,
            roles = listOf(
                RoleConfig(id = HOST_ROLE, title = "Host", instructions = PROMPT),
                RoleConfig(id = DOER_ROLE, title = "Doer", instructions = PROMPT),
            ),
        ),
        seats = mapOf(HOST_ROLE to host.descriptor, DOER_ROLE to doer.descriptor),
        goal = goal(GOAL_TEXT),
        policy = policy,
    )

    private suspend fun storeMemory(
        approach: String,
        learnings: String,
        taskType: String = MemoryTaskTypes.GENERIC,
        tags: List<String> = listOf(SCOPE),
        into: MemoryStore = store,
    ) {
        into.knowledge.storeKnowledge(
            knowledge = Knowledge.FromOutcome(
                outcomeId = "outcome-under-test",
                approach = approach,
                learnings = learnings,
                timestamp = Clock.System.now(),
            ),
            tags = tags,
            taskType = taskType,
            runId = "an-earlier-run",
        ).getOrThrow()
    }

    /**
     * The "# Recalled context" section of [prompt], and nothing else.
     *
     * Sliced rather than searched whole because an assertion over the whole prompt would
     * pass on a copy rendered anywhere in the call and prove nothing about this section.
     */
    private fun recalledSection(prompt: String): String {
        assertTrue(prompt.contains(RECALLED_HEADING), "no recalled section in: $prompt")
        // The preamble names the closing marker in a sentence; only the marker has its own line.
        return prompt.substringAfter(RECALLED_HEADING).substringBefore("\n<<<END DATA>>>")
    }

    private fun recalls(runId: String): List<MemoryEvent.KnowledgeRecalled> =
        rows(runId).mapNotNull { decode(it) as? MemoryEvent.KnowledgeRecalled }

    private fun rows(runId: String): List<EventStore> =
        door.database.eventStoreQueries.getEventsByRunId(runId).executeAsList()

    private fun decode(row: EventStore): Event =
        DEFAULT_JSON.decodeFromString(Event.serializer(), row.payload)

    private companion object {
        const val SDK_ID = "hosted-recall-test-sdk"
        const val HOST_ID = "seat-host"
        const val DOER_ID = "seat-doer"
        const val SCOPE = "recipes"
        const val DOER_SCOPE = "uploads"
        const val GOAL_TEXT = "Add a retry to the uploader"
        const val ARC_TASK_TYPE = "arc-capture"
        const val RECALLED_HEADING = "# Recalled context"
        const val KNOWLEDGE_BLOCK = "Past Knowledge:"

        const val MEMORY_APPROACH = "Retried the upload with a capped backoff"
        const val MEMORY_LEARNINGS = "Three attempts was enough; the fourth never helped"
        const val DOER_APPROACH = "Read the server's retry header first"
        const val DOER_LEARNINGS = "The header already said how long to wait"
        const val DOC_TITLE = "Uploader runbook"
        const val DOC_TEXT = "The uploader retries on 503 and gives up on 400"
        const val DOC_SOURCE = "runbooks/uploader.md"
        const val DROPPED_TITLE = "Fourth note"

        const val ROLE_BODY = "You look after uploads."
        const val ROLE_PLAN_RULE = "Plan the retry before the upload."
        const val LAST_BODY = "Uploads go to one bucket."

        const val LONG_APPROACH = "An approach whose description runs on well past the clip"
        const val LONG_LEARNINGS = "A learning\nsplit over lines\nand far longer than the clip allows"
        const val LONG_TITLE = "A document title that also runs on past the clip"
        const val LONG_TEXT = "Saved text\nwith newlines in it\nand plenty more characters than fit"

        fun corpusTitle(scope: String): String = "Notes on $scope"

        val HOST_ROLE = RoleId("planner")
        val DOER_ROLE = RoleId("scout")
        val PROMPT = PromptRef(id = "test-prompt", version = 1)
        val AI_CONFIGURATION = AIConfiguration_Default(
            provider = AIProvider_Anthropic,
            model = AIModel_Claude.Sonnet_5,
        )
    }
}
