package com.ai.assistance.quro.ui.chat

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import com.ai.assistance.quro.agent.jobs.AgentJobRegistry
import com.ai.assistance.quro.agent.jobs.AgentJobState
import com.ai.assistance.quro.agent.jobs.SubAgentTerminationStore
import com.ai.assistance.quro.agent.runtime.AgentDirectory
import com.ai.assistance.quro.agent.runtime.AgentTaskEntity
import com.ai.assistance.quro.agent.runtime.AgentTaskPersistence
import com.ai.assistance.quro.agent.runtime.CollabFeed
import com.ai.assistance.quro.agent.runtime.ManualTaskChildOccupancy
import com.ai.assistance.quro.agent.runtime.ManualTaskDispatch
import com.ai.assistance.quro.agent.runtime.ManualTaskLauncher
import com.ai.assistance.quro.data.AutoCompactPrefs
import com.ai.assistance.quro.data.FastModePrefs
import com.ai.assistance.quro.data.db.AppDatabase
import com.ai.assistance.quro.data.db.MessageEntity
import com.ai.assistance.quro.data.model.LLMModel
import com.ai.assistance.quro.data.model.ModelEntry
import com.ai.assistance.quro.data.model.ModelGroup
import com.ai.assistance.quro.data.model.ProviderCredential
import com.ai.assistance.quro.data.model.ProviderInstance
import com.ai.assistance.quro.data.model.ProviderType
import com.ai.assistance.quro.data.model.RoutingStrategy
import com.ai.assistance.quro.data.repository.ChatRepository
import com.ai.assistance.quro.data.repository.ProviderRepository
import com.ai.assistance.quro.data.session.SessionRuntime
import com.ai.assistance.quro.logging.AppLogger
import com.ai.assistance.quro.sandbox.ExecutionCoordinator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// Behavioral lifecycle and concurrency tests driving real ManualTaskChildStarter,
// ChatViewModel, ManualTaskChildOccupancy, AgentJobRegistry, AgentDirectory, and
// CollabFeed against a local MockWebServer.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ManualTaskLifecycleTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private lateinit var chatRepo: ChatRepository
    private lateinit var providerRepo: ProviderRepository
    private lateinit var server: MockWebServer
    private lateinit var ioScope: CoroutineScope
    private val createdSessions = mutableListOf<String>()
    private val createdGroups = mutableListOf<String>()
    private val createdEntries = mutableListOf<String>()
    private val createdInstances = mutableListOf<String>()
    private val openLatches = CopyOnWriteArrayList<CountDownLatch>()
    private var initialAutoCompact = false

    @Before
    fun setUp() {
        SessionRuntime.bind(ChatSessionRuntime)
        AppLogger.primeContext(app)
        FastModePrefs.prime(app)
        AutoCompactPrefs.prime(app)
        ExecutionCoordinator.init(app)
        SubAgentTerminationStore.install(app.filesDir)

        val db = AppDatabase.getInstance(app)
        chatRepo = ChatRepository(db.chatDao())
        providerRepo = ProviderRepository(app)
        val runtimeDao = db.agentRuntimeDao()
        AgentTaskPersistence.install(runtimeDao)
        AgentDirectory.install(runtimeDao)

        server = MockWebServer()
        server.start()
        ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        initialAutoCompact = AutoCompactPrefs.isEnabled()
        AgentJobRegistry.resetForTest()
        ManualTaskChildOccupancy.resetForTest()
        ChatViewModelStore.setActiveSession(null)

        ManualTaskChildStarter.childVmResolverForTest = { _, sid ->
            vmFor(sid, ChatViewModelStore.PoolKind.CHILD)
        }

        runBlocking(Dispatchers.IO) {
            AgentDirectory.reconcileColdStart()
            AgentDirectory.awaitColdStartReconcile()
            for (pendingId in ManualTaskLauncher.pendingIds(app)) {
                ManualTaskLauncher.markCancelled(app, pendingId, "test setup cleanup")
            }
        }
    }

    @After
    fun tearDown() {
        ManualTaskChildStarter.childVmResolverForTest = null
        openLatches.forEach { it.countDown() }
        ioScope.cancel()
        runCatching { AutoCompactPrefs.setEnabled(app, initialAutoCompact) }
        AgentJobRegistry.resetForTest()
        ManualTaskChildOccupancy.resetForTest()
        ChatViewModelStore.setActiveSession(null)
        createdSessions.forEach { runCatching { ChatViewModelStore.release(it) } }
        pumpMainLooper(50)
        createdGroups.forEach { runCatching { providerRepo.removeGroup(it) } }
        createdEntries.forEach { runCatching { providerRepo.removeEntry(it) } }
        createdInstances.forEach {
            runCatching { providerRepo.deleteApiKey(it) }
            runCatching { providerRepo.removeInstance(it) }
        }
        runCatching { server.shutdown() }
    }

    private fun vmFor(
        sessionId: String,
        kind: ChatViewModelStore.PoolKind = ChatViewModelStore.PoolKind.CHILD,
    ): ChatViewModel {
        val owner = ChatViewModelStore.ownerFor(sessionId, kind)
        return ViewModelProvider(
            owner,
            ChatViewModel.factory(
                sessionId = sessionId,
                chatRepository = chatRepo,
                providerRepository = providerRepo,
                appContext = app,
                memoryRepository = null,
                skillRepository = null,
                mcpRepository = null,
            ),
        )[ChatViewModel::class.java]
    }

    private fun pumpMainLooper(timeoutMs: Long = 50L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.currentTimeMillis() >= deadline) break
            Thread.sleep(5)
        }
    }

    private fun awaitUntil(
        description: String,
        timeoutMs: Long = 8_000L,
        predicate: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Timed out waiting for: $description", predicate())
    }

    // Robolectric runs Main Looper in PAUSED mode: pump idle() while awaiting off-thread latches so
    // Dispatchers.Main.immediate continuations execute without deadlocking the test thread.
    private fun awaitLatch(description: String, latch: CountDownLatch, timeoutMs: Long = 8_000L) {
        awaitUntil(description, timeoutMs) { latch.count == 0L }
    }

    private fun sseOk(text: String = "mock-ok"): MockResponse {
        val escaped = text.replace("\"", "\\\"").replace("\n", "\\n")
        val body =
            "data: {\"id\":\"cmpl-1\",\"object\":\"chat.completion.chunk\"," +
                "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"$escaped\"}," +
                "\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
        return MockResponse()
            .setHeader("Content-Type", "text/event-stream")
            .setBody(body)
    }

    private fun sseErrorInvalidParam(msg: String = "invalid_request_error: forced compact failure"): MockResponse =
        MockResponse()
            .setResponseCode(400)
            .setHeader("Content-Type", "application/json")
            .setBody("""{"error":{"message":"$msg","type":"invalid_request_error"}}""")

    private data class GroupSetup(
        val instance: ProviderInstance,
        val entry: ModelEntry,
        val group: ModelGroup,
    )

    private fun createGroupSetup(
        enabled: Boolean = true,
        contextLimitTokens: Int? = null,
    ): GroupSetup {
        val suffix = UUID.randomUUID().toString().take(8)
        val inst = ProviderInstance(
            id = "inst-mt-$suffix",
            label = "Mock $suffix",
            providerType = ProviderType.openAI,
            credentialType = ProviderCredential.apiKey,
            isEnabled = enabled,
            customBaseURL = server.url("/v1").toString().trimEnd('/'),
        )
        providerRepo.addInstance(inst)
        providerRepo.saveApiKey(inst.id, "test-key-$suffix")
        createdInstances += inst.id

        val modelId = "mock-gpt-$suffix"
        providerRepo.addEntry(
            ModelEntry(
                providerInstanceId = inst.id,
                baseModel = LLMModel(id = modelId, displayName = "Mock $suffix", provider = "OpenAI"),
                isCustom = true,
                uuid = "${inst.id}/$modelId",
            ),
        )
        val entry = providerRepo.entriesFor(inst.id).first { it.baseModel.id == modelId }
        createdEntries += entry.id

        val group = ModelGroup(
            id = "grp-mt-$suffix",
            name = "Group $suffix",
            memberEntryIds = mutableListOf(entry.id),
            strategy = RoutingStrategy.fallback,
            contextLimitTokens = contextLimitTokens,
        )
        providerRepo.addGroup(group)
        createdGroups += group.id
        return GroupSetup(inst, entry, group)
    }

    private fun createSessionPair(groupSetup: GroupSetup): Pair<String, String> = runBlocking(Dispatchers.IO) {
        val modelId = groupSetup.entry.baseModel.id
        val binding = """{"type":"group","groupId":"${groupSetup.group.id}"}"""
        val root = chatRepo.createSession(modelId = modelId, title = "Root-${UUID.randomUUID().toString().take(6)}")
        createdSessions += root.id
        chatRepo.updateSessionBinding(root.id, binding, modelId)

        val child = chatRepo.createSession(
            modelId = modelId,
            title = "Child-${UUID.randomUUID().toString().take(6)}",
            parentSessionId = root.id,
            parentToolUseId = null,
        )
        createdSessions += child.id
        chatRepo.updateSessionBinding(child.id, binding, modelId)
        root.id to child.id
    }

    private fun seedHeavyHistory(childId: String) = runBlocking(Dispatchers.IO) {
        val dao = chatRepo.dao
        val chunk = "Chapter draft narrative context padding line for compaction threshold trigger. ".repeat(35)
        for (i in 0 until 6) {
            val role = if (i % 2 == 0) "user" else "assistant"
            dao.insertMessage(
                MessageEntity(
                    id = "hist-$childId-$i",
                    sessionId = childId,
                    role = role,
                    partsJson = """[{"type":"text","value":"msg-$i $chunk"}]""",
                    createdAt = 1_000L + i,
                    sortOrder = i,
                ),
            )
        }
    }

    private fun dispatchTask(
        rootId: String,
        childId: String,
        goal: String,
        writePaths: String = "chapters/draft",
    ): ManualTaskDispatch.DispatchOutcome = runBlocking(Dispatchers.IO) {
        ManualTaskDispatch.dispatch(
            context = app,
            chatRepository = chatRepo,
            isGroupRoomAnchor = { false },
            request = ManualTaskDispatch.Request(
                sourceSessionId = rootId,
                sourceWorkId = null,
                goal = goal,
                rawWritePaths = writePaths,
                target = ManualTaskDispatch.TargetChoice.Existing(childId),
                confirmedSingleTask = true,
            ),
        ).getOrThrow()
    }

    @Test
    fun `concurrent manual dispatch to same child rejects second task without disrupting first`() {
        val setup = createGroupSetup(enabled = true)
        val (rootId, childId) = createSessionPair(setup)

        val streamGate = CountDownLatch(1).also { openLatches += it }
        val requestHit = CountDownLatch(1)
        val bodies = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                bodies += request.body.readUtf8()
                requestHit.countDown()
                streamGate.await(5, TimeUnit.SECONDS)
                return sseOk("task1-done")
            }
        }

        val d1 = dispatchTask(rootId, childId, "TASK_ONE_GOAL", writePaths = "chapters/ch1")
        val plan2 = ManualTaskLauncher.Plan(
            taskId = "task-two-${UUID.randomUUID().toString().take(8)}",
            parentSessionId = rootId,
            childSessionId = childId,
            title = "Second task",
            prompt = "TASK_TWO_SHOULD_NOT_RUN",
            writePaths = listOf("chapters/ch2"),
        )

        val r1 = CompletableDeferred<Result<Unit>>()
        ioScope.launch {
            r1.complete(ManualTaskChildStarter.start(app, d1.taskId))
        }

        awaitUntil("Task 1 should reach provider (requestHit=${requestHit.count})") {
            val jobState = AgentJobRegistry.job(d1.taskId)?.state
            requestHit.count == 0L ||
                (r1.isCompleted && runBlocking { r1.await() }.isFailure) ||
                jobState == AgentJobState.DONE ||
                jobState == AgentJobState.FAILED ||
                jobState == AgentJobState.CANCELLED
        }
        assertEquals(
            "Task 1 should reach provider; r1=${if (r1.isCompleted) runBlocking { r1.await() } else "active"} job=${AgentJobRegistry.job(d1.taskId)} bodies=${bodies.size}",
            0L,
            requestHit.count,
        )
        awaitUntil("Task 1 running in registry") {
            AgentJobRegistry.job(d1.taskId)?.state == AgentJobState.RUNNING
        }
        val childVm = vmFor(childId, ChatViewModelStore.PoolKind.CHILD)
        assertEquals(d1.taskId, childVm.helperConfig?.jobId)
        assertEquals(listOf("chapters/ch1"), childVm.helperConfig?.allowedWritePaths)
        assertTrue(ManualTaskChildOccupancy.isOccupied(childId))

        // Competing start on same child must fail immediately without touching Task 1 config or occupancy.
        val r2 = runCatching {
            runBlocking {
                ManualTaskChildStarter.startPlanOnMain(
                    plan = plan2,
                    hasOtherActiveTask = { false },
                    resolveChildVm = { childVm },
                )
            }
        }
        assertTrue("Second dispatch to occupied child must fail", r2.isFailure)
        assertEquals(d1.taskId, ManualTaskChildOccupancy.activeTaskId(childId))
        assertEquals(d1.taskId, childVm.helperConfig?.jobId)
        assertEquals(listOf("chapters/ch1"), childVm.helperConfig?.allowedWritePaths)

        streamGate.countDown()
        awaitUntil("Task 1 completed") {
            r1.isCompleted && AgentJobRegistry.job(d1.taskId)?.state == AgentJobState.DONE
        }
        assertTrue(runBlocking { r1.await() }.isSuccess)
        assertEquals("Only Task 1 should hit provider", 1, bodies.size)
        assertTrue(bodies.single().contains("TASK_ONE_GOAL"))
        assertFalse(ManualTaskChildOccupancy.isOccupied(childId))
        assertNull("helperConfig must restore to null after completion", childVm.helperConfig)
    }

    @Test
    fun `provider wait keeps helperConfig null, blocks normal and rpc sends, then commits and restores cleanly`() {
        val setup = createGroupSetup(enabled = false)
        val (rootId, childId) = createSessionPair(setup)

        val bodies = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                bodies += request.body.readUtf8()
                return sseOk("after-provider-wait")
            }
        }

        val outcome = dispatchTask(rootId, childId, "DELAYED_PROVIDER_TASK", writePaths = "chapters/draft")
        val startResult = CompletableDeferred<Result<Unit>>()
        ioScope.launch {
            startResult.complete(ManualTaskChildStarter.start(app, outcome.taskId))
        }

        awaitUntil("starter occupies child during provider wait") {
            ManualTaskChildOccupancy.activeTaskId(childId) == outcome.taskId &&
                AgentJobRegistry.job(outcome.taskId)?.state == AgentJobState.PENDING
        }
        val childVm = vmFor(childId, ChatViewModelStore.PoolKind.CHILD)
        awaitUntil("childVm finished initial load with null provider") {
            childVm.sessionLoadedState.value && childVm.activeEntryId.value == null
        }

        // Critical invariant: during provider wait, helperConfig MUST remain null while occupancy is already enforced.
        assertNull("helperConfig must NOT be set before provider resolves", childVm.helperConfig)
        assertTrue("hasWorkInFlight guards against LRU eviction during provider wait", childVm.hasWorkInFlight())

        // Normal user send, headless submitPrompt, retryLast, resume, and runCompactNow must all be blocked cleanly.
        childVm.setInputText("user-typed-during-wait")
        childVm.sendMessage("user-typed-during-wait")
        assertEquals(ChatViewModel.MANUAL_TASK_OCCUPIED_ERROR, childVm.error.value)
        assertEquals("user-typed-during-wait", childVm.inputText.value)
        assertTrue(childVm.promptQueue.value.isEmpty())

        val rpcOutcome = childVm.submitPrompt("external-rpc-during-wait")
        assertEquals(ChatViewModel.SubmitOutcome.Rejected("manual_task_in_progress"), rpcOutcome)
        childVm.retryLast()
        childVm.resume()
        childVm.runCompactNow()
        assertEquals("No hijack request may hit server during provider wait", 0, bodies.size)
        assertNull(childVm.helperConfig)

        // Enable provider now; task proceeds atomically once activeEntryId resolves.
        providerRepo.updateInstance(setup.instance.copy(isEnabled = true))

        awaitUntil("task finishes after provider becomes ready") {
            startResult.isCompleted && AgentJobRegistry.job(outcome.taskId)?.state == AgentJobState.DONE
        }
        assertTrue(runBlocking { startResult.await() }.isSuccess)
        assertEquals(1, bodies.size)
        assertTrue(bodies.single().contains("DELAYED_PROVIDER_TASK"))
        assertNull("helperConfig must restore after completion", childVm.helperConfig)
        assertFalse(ManualTaskChildOccupancy.isOccupied(childId))

        // After manual task finishes, normal sends work normally with helperConfig == null.
        val afterOutcome = childVm.submitPrompt("AFTER_TASK_NORMAL_MESSAGE")
        assertTrue("Normal send after release must succeed, got $afterOutcome", afterOutcome is ChatViewModel.SubmitOutcome.Sent)
        awaitUntil("post-task normal turn finishes") {
            !childVm.isStreaming.value && bodies.size == 2
        }
        assertTrue(bodies[1].contains("AFTER_TASK_NORMAL_MESSAGE"))
    }

    @Test
    fun `provider readiness timeout cleans up occupancy, leaves helperConfig null, and marks failed`() {
        val setup = createGroupSetup(enabled = false)
        val (rootId, childId) = createSessionPair(setup)
        val childVm = vmFor(childId, ChatViewModelStore.PoolKind.CHILD)
        awaitUntil("childVm loaded with null provider") {
            childVm.sessionLoadedState.value && childVm.activeEntryId.value == null
        }

        val plan = ManualTaskLauncher.Plan(
            taskId = "timeout-task-${UUID.randomUUID().toString().take(8)}",
            parentSessionId = rootId,
            childSessionId = childId,
            title = "Timeout Task",
            prompt = "SHOULD_TIMEOUT",
            writePaths = listOf("chapters/timeout"),
        )

        val result = runCatching {
            runBlocking {
                ManualTaskChildStarter.startPlanOnMain(
                    plan = plan,
                    hasOtherActiveTask = { false },
                    resolveChildVm = { childVm },
                    providerReadyTimeoutMs = 80L,
                )
            }
        }
        assertTrue(result.isFailure)
        assertEquals(AgentJobState.FAILED, AgentJobRegistry.job(plan.taskId)?.state)
        assertNull(childVm.helperConfig)
        assertFalse(ManualTaskChildOccupancy.isOccupied(childId))
    }

    @Test
    fun `busy child with pending compact prompt refuses manual task cleanly`() {
        val setup = createGroupSetup(enabled = true, contextLimitTokens = 2_000)
        val (rootId, childId) = createSessionPair(setup)
        seedHeavyHistory(childId)

        val childVm = vmFor(childId, ChatViewModelStore.PoolKind.CHILD)
        awaitUntil("childVm ready with history") {
            childVm.activeEntryId.value != null && childVm.sessionLoadedState.value
        }
        assertNull("manual child must not get fake helperConfig on load", childVm.helperConfig)
        childVm.setAutoCompactEnabled(false)
        // Trigger ASK_USER dialog state so pendingSendText + showCompactBeforeSendPrompt are set.
        childVm.sendMessage("user-message-awaiting-compact-choice")
        assertTrue(childVm.showCompactBeforeSendPrompt.value)
        assertTrue(childVm.isManualTaskBusyOnSession())

        val outcome = dispatchTask(rootId, childId, "SHOULD_REFUSE_BUSY_PENDING_COMPACT")
        val result = CompletableDeferred<Result<Unit>>()
        ioScope.launch {
            result.complete(ManualTaskChildStarter.start(app, outcome.taskId))
        }
        awaitUntil("busy child refuses manual task") { result.isCompleted }
        assertTrue(runBlocking { result.await() }.isFailure)
        assertNull(childVm.helperConfig)
        assertFalse(ManualTaskChildOccupancy.isOccupied(childId))
        assertTrue("Pending user prompt dialog stays intact", childVm.showCompactBeforeSendPrompt.value)
        childVm.cancelCompactBeforeSend()
    }

    @Test
    fun `pre-send auto-compaction failure fails task without ever sending goal or leaving delayed send`() {
        val setup = createGroupSetup(enabled = true, contextLimitTokens = 2_000)
        val (rootId, childId) = createSessionPair(setup)
        seedHeavyHistory(childId)

        val bodies = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                bodies += request.body.readUtf8()
                return sseErrorInvalidParam()
            }
        }

        val outcome = dispatchTask(rootId, childId, "UNIQUE_GOAL_MUST_NOT_SEND_ON_COMPACT_FAIL", writePaths = "chapters/draft")
        val result = CompletableDeferred<Result<Unit>>()
        ioScope.launch {
            result.complete(ManualTaskChildStarter.start(app, outcome.taskId))
        }

        awaitUntil("manual task fails due to pre-send compaction error") { result.isCompleted }
        assertTrue("Task must fail when pre-send compaction fails", runBlocking { result.await() }.isFailure)

        // Pump main looper extra cycles to ensure no orphaned compactAndSendPending coroutine fires afterwards.
        pumpMainLooper(300)

        val childVm = vmFor(childId, ChatViewModelStore.PoolKind.CHILD)
        assertTrue("Compaction call should have run", bodies.isNotEmpty())
        assertFalse(
            "Manual task goal MUST NOT be sent after compaction failure",
            bodies.any { it.contains("UNIQUE_GOAL_MUST_NOT_SEND_ON_COMPACT_FAIL") },
        )
        assertFalse(childVm.isCompacting.value)
        assertFalse(childVm.isStreaming.value)
        assertNull(childVm.helperConfig)
        assertFalse(ManualTaskChildOccupancy.isOccupied(childId))
        assertEquals(AgentJobState.FAILED, AgentJobRegistry.job(outcome.taskId)?.state)
        val dbTask = runBlocking(Dispatchers.IO) { CollabFeed.dao(app).task(outcome.taskId) }
        assertEquals("failed", dbTask?.state)
    }

    @Test
    fun `cancelling manual task during pre-send compaction aborts cleanly as cancelled without sending goal`() {
        val setup = createGroupSetup(enabled = true, contextLimitTokens = 2_000)
        val (rootId, childId) = createSessionPair(setup)
        seedHeavyHistory(childId)

        val compactStarted = CountDownLatch(1)
        val compactHold = CountDownLatch(1).also { openLatches += it }
        val bodies = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                bodies += request.body.readUtf8()
                compactStarted.countDown()
                compactHold.await(5, TimeUnit.SECONDS)
                return sseOk("late compact summary")
            }
        }

        val outcome = dispatchTask(rootId, childId, "UNIQUE_GOAL_MUST_NOT_SEND_ON_COMPACT_CANCEL")
        val result = CompletableDeferred<Result<Unit>>()
        ioScope.launch {
            result.complete(ManualTaskChildStarter.start(app, outcome.taskId))
        }

        awaitLatch("Compaction request should reach server", compactStarted)
        val childVm = vmFor(childId, ChatViewModelStore.PoolKind.CHILD)
        awaitUntil("childVm entered compacting") { childVm.isCompacting.value }
        assertNull("helperConfig stays unset during pre-send compaction", childVm.helperConfig)

        AgentJobRegistry.cancel(outcome.taskId, "user-cancel-compacting")
        compactHold.countDown()

        awaitUntil("cancelled task completes startup unwind") { result.isCompleted }
        pumpMainLooper(300)

        assertEquals(AgentJobState.CANCELLED, AgentJobRegistry.job(outcome.taskId)?.state)
        val dbTask = runBlocking(Dispatchers.IO) { CollabFeed.dao(app).task(outcome.taskId) }
        assertEquals("cancelled", dbTask?.state)
        assertFalse(
            "Goal must NEVER be sent after cancellation during compaction",
            bodies.any { it.contains("UNIQUE_GOAL_MUST_NOT_SEND_ON_COMPACT_CANCEL") },
        )
        assertNull(childVm.helperConfig)
        assertFalse(ManualTaskChildOccupancy.isOccupied(childId))
    }

    @Test
    fun `pre-send auto-compaction success proceeds atomically with helper grants and restores on done`() {
        val setup = createGroupSetup(enabled = true, contextLimitTokens = 2_000)
        val (rootId, childId) = createSessionPair(setup)
        seedHeavyHistory(childId)

        val bodies = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                bodies += body
                return if (body.contains("COMPACT_SUCCESS_GOAL")) {
                    sseOk("manual-task-turn-complete")
                } else {
                    sseOk("compacted summary of earlier chapters")
                }
            }
        }

        val outcome = dispatchTask(rootId, childId, "COMPACT_SUCCESS_GOAL", writePaths = "chapters/ch2")
        val result = CompletableDeferred<Result<Unit>>()
        ioScope.launch {
            result.complete(ManualTaskChildStarter.start(app, outcome.taskId))
        }

        awaitUntil("compacted manual task reaches DONE") {
            result.isCompleted && AgentJobRegistry.job(outcome.taskId)?.state == AgentJobState.DONE
        }
        assertTrue(runBlocking { result.await() }.isSuccess)
        assertTrue("Expected compact + task prompt calls, got ${bodies.size}", bodies.size >= 2)
        assertFalse(bodies.first().contains("COMPACT_SUCCESS_GOAL"))
        assertTrue(bodies.last().contains("COMPACT_SUCCESS_GOAL"))

        val childVm = vmFor(childId, ChatViewModelStore.PoolKind.CHILD)
        assertNull("helperConfig must restore after completion", childVm.helperConfig)
        assertFalse(ManualTaskChildOccupancy.isOccupied(childId))
        val dbTask = runBlocking(Dispatchers.IO) { CollabFeed.dao(app).task(outcome.taskId) }
        assertEquals("done", dbTask?.state)
    }

    @Test
    fun `normal compactAndSendPending cancelled via cancelCompact does not send delayed prompt`() {
        val setup = createGroupSetup(enabled = true, contextLimitTokens = 2_000)
        val (rootId, _) = createSessionPair(setup)
        seedHeavyHistory(rootId)

        val compactStarted = CountDownLatch(1)
        val compactHold = CountDownLatch(1).also { openLatches += it }
        val bodies = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                bodies += request.body.readUtf8()
                compactStarted.countDown()
                compactHold.await(5, TimeUnit.SECONDS)
                return sseOk("late summary")
            }
        }

        val vm = vmFor(rootId, ChatViewModelStore.PoolKind.NORMAL)
        awaitUntil("rootVm ready with history") {
            vm.activeEntryId.value != null && vm.sessionLoadedState.value
        }
        vm.setAutoCompactEnabled(true)

        val outcome = vm.submitPrompt("USER_PROMPT_CANCELLED_DURING_COMPACT")
        assertEquals(ChatViewModel.SubmitOutcome.Compacting, outcome)
        awaitLatch("compaction should reach server", compactStarted)

        vm.cancelCompact()
        compactHold.countDown()
        pumpMainLooper(300)

        assertFalse("compacting should stop", vm.isCompacting.value)
        assertFalse(
            "Cancelled pre-send compaction must NOT still fire delayed prompt",
            bodies.any { it.contains("USER_PROMPT_CANCELLED_DURING_COMPACT") },
        )
    }

    @Test
    fun `cancelling active manual task via registry or UI cancelStream restores helperConfig and releases child`() {
        val setup = createGroupSetup(enabled = true)
        val (rootId, childId) = createSessionPair(setup)

        // (a) Registry cancel during active stream
        val gateA = CountDownLatch(1).also { openLatches += it }
        val hitA = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                hitA.countDown()
                gateA.await(5, TimeUnit.SECONDS)
                return sseOk("late")
            }
        }

        val dA = dispatchTask(rootId, childId, "CANCEL_VIA_REGISTRY", writePaths = "chapters/a")
        val rA = CompletableDeferred<Result<Unit>>()
        ioScope.launch { rA.complete(ManualTaskChildStarter.start(app, dA.taskId)) }
        awaitLatch("Task A reaches server", hitA)
        awaitUntil("Task A running") { AgentJobRegistry.job(dA.taskId)?.state == AgentJobState.RUNNING }

        val childVm = vmFor(childId, ChatViewModelStore.PoolKind.CHILD)
        // Normal user send while streaming must NOT enqueue onto manual task's promptQueue.
        childVm.sendMessage("should-not-queue-onto-manual-task")
        assertTrue(childVm.promptQueue.value.isEmpty())
        assertEquals(ChatViewModel.MANUAL_TASK_OCCUPIED_ERROR, childVm.error.value)

        AgentJobRegistry.cancel(dA.taskId, "user-cancelled-task")
        gateA.countDown()
        awaitUntil("Task A cleanup completes") {
            !ManualTaskChildOccupancy.isOccupied(childId) && !childVm.isStreaming.value
        }
        assertEquals(AgentJobState.CANCELLED, AgentJobRegistry.job(dA.taskId)?.state)
        assertNull("helperConfig must restore after registry cancel", childVm.helperConfig)

        // (b) Direct UI Stop (cancelStream) on childVm must also mark task CANCELLED, not DONE.
        val gateB = CountDownLatch(1).also { openLatches += it }
        val hitB = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                hitB.countDown()
                gateB.await(5, TimeUnit.SECONDS)
                return sseOk("late-b")
            }
        }
        val dB = dispatchTask(rootId, childId, "CANCEL_VIA_UI_STOP", writePaths = "chapters/b")
        val rB = CompletableDeferred<Result<Unit>>()
        ioScope.launch { rB.complete(ManualTaskChildStarter.start(app, dB.taskId)) }
        awaitLatch("Task B reaches server", hitB)
        awaitUntil("Task B running") { AgentJobRegistry.job(dB.taskId)?.state == AgentJobState.RUNNING }

        childVm.cancelStream()
        gateB.countDown()
        awaitUntil("Task B finishes as CANCELLED after UI Stop") {
            !ManualTaskChildOccupancy.isOccupied(childId) &&
                AgentJobRegistry.job(dB.taskId)?.state == AgentJobState.CANCELLED
        }
        assertNull("helperConfig must restore after UI Stop", childVm.helperConfig)
        awaitUntil("Task B cancelled state persists in DB") {
            runBlocking(Dispatchers.IO) { CollabFeed.dao(app).task(dB.taskId)?.state } == "cancelled"
        }
    }

    @Test
    fun `cold start reconcile closes stale running task before resumePending starts pending task`() {
        val setup = createGroupSetup(enabled = true)
        val (rootId, childId) = createSessionPair(setup)
        val (secondRootId, secondChildId) = createSessionPair(setup)

        val bodies = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                bodies += request.body.readUtf8()
                return sseOk("resumed-pending-done")
            }
        }

        val pendingOutcome = dispatchTask(secondRootId, secondChildId, "COLD_START_PENDING_GOAL", writePaths = "chapters/resumed")

        val staleRunningId = "stale-run-${UUID.randomUUID().toString().take(8)}"
        val now = System.currentTimeMillis()
        runBlocking(Dispatchers.IO) {
            CollabFeed.dao(app).upsertTask(
                AgentTaskEntity(
                    id = staleRunningId,
                    correlationId = staleRunningId,
                    parentSessionId = rootId,
                    runSessionId = childId,
                    parentToolUseId = staleRunningId,
                    title = "Stale Running",
                    label = "手动派发",
                    origin = ManualTaskDispatch.ORIGIN_MANUAL,
                    triggerKind = "Immediate",
                    triggerJson = "{}",
                    targetKind = "ChildOfCurrent",
                    targetSessionId = rootId,
                    prompt = "STALE_PROMPT",
                    thenKind = "None",
                    state = "running",
                    createdAt = now - 10_000L,
                    updatedAt = now - 5_000L,
                    startedAt = now - 9_000L,
                ),
            )
        }

        // Simulate app restart lifecycle: reconcile closes stale 'running' row, then resumePending starts 'pending'.
        runBlocking(Dispatchers.IO) { AgentDirectory.reconcile(now) }
        ManualTaskChildStarter.resumePending(app)

        awaitUntil("pending manual task completes after cold-start reconcile") {
            AgentJobRegistry.job(pendingOutcome.taskId)?.state == AgentJobState.DONE
        }
        awaitUntil("pending manual task done state persists in DB") {
            runBlocking(Dispatchers.IO) { CollabFeed.dao(app).task(pendingOutcome.taskId)?.state } == "done"
        }
        val staleRow = runBlocking(Dispatchers.IO) { CollabFeed.dao(app).task(staleRunningId) }
        val pendingRow = runBlocking(Dispatchers.IO) { CollabFeed.dao(app).task(pendingOutcome.taskId) }
        assertEquals("failed", staleRow?.state)
        assertEquals(AgentDirectory.INTERRUPTED_REASON, staleRow?.lastError)
        assertEquals("done", pendingRow?.state)
        val secondChildVm = vmFor(secondChildId, ChatViewModelStore.PoolKind.CHILD)
        assertTrue(
            "Expected COLD_START_PENDING_GOAL request; bodies=${bodies.size} job=${AgentJobRegistry.job(pendingOutcome.taskId)} error=${secondChildVm.error.value} msgs=${secondChildVm.messages.value.map { "${it.role}:${it.error}:${it.content.take(40)}" }}",
            bodies.any { it.contains("COLD_START_PENDING_GOAL") },
        )
        assertNull(secondChildVm.helperConfig)
        assertFalse(ManualTaskChildOccupancy.isOccupied(secondChildId))
    }
}
