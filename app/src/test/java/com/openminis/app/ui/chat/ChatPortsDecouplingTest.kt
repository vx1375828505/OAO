package com.ai.assistance.quro.ui.chat

import android.content.Context
import androidx.room.Room
import com.ai.assistance.quro.ProductionSources
import com.ai.assistance.quro.agent.userask.UserAskPromptText
import com.ai.assistance.quro.browser.BrowserTabPool
import com.ai.assistance.quro.data.db.AppDatabase
import com.ai.assistance.quro.data.db.CompactMarkerEntity
import com.ai.assistance.quro.data.db.MessageEntity
import com.ai.assistance.quro.data.model.AgentToolDefinition
import com.ai.assistance.quro.data.model.LLMMessage
import com.ai.assistance.quro.data.model.LLMModel
import com.ai.assistance.quro.data.model.LLMResponse
import com.ai.assistance.quro.data.model.LLMStreamChunk
import com.ai.assistance.quro.data.model.ModelEntry
import com.ai.assistance.quro.data.model.ModelGroup
import com.ai.assistance.quro.data.model.ProviderCredential
import com.ai.assistance.quro.data.model.ProviderInstance
import com.ai.assistance.quro.data.model.ProviderType
import com.ai.assistance.quro.data.model.RoutingStrategy
import com.ai.assistance.quro.data.model.ThinkingLevel
import com.ai.assistance.quro.data.repository.ChatRepository
import com.ai.assistance.quro.data.repository.MemoryRepository
import com.ai.assistance.quro.data.repository.ProviderRepository
import com.ai.assistance.quro.data.repository.SkillRepository
import com.ai.assistance.quro.provider.LLMProvider
import com.ai.assistance.quro.tools.ToolExecutionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.nio.file.Files

/**
 * [T-layer-decouple] Verifies the final round of ChatViewModel decoupling across
 * chat state mapping, tool execution, session lifecycle / title generation, and
 * model/group routing behind explicit narrow host interfaces.
 */
@RunWith(RobolectricTestRunner::class)
class ChatPortsDecouplingTest {

    private lateinit var tempDir: File
    private lateinit var db: AppDatabase
    private lateinit var chatRepo: ChatRepository
    private lateinit var providerRepo: ProviderRepository
    private lateinit var testScope: CoroutineScope

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        tempDir = Files.createTempDirectory("chat-ports-decouple").toFile()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        chatRepo = ChatRepository(db.chatDao())
        providerRepo = ProviderRepository(app)
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        testScope.cancel()
        db.close()
        tempDir.deleteRecursively()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> unsafeAllocate(cls: Class<T>): T =
        com.ai.assistance.quro.imagerepro.ImageRealFixtures.allocate(cls) as T

    private fun fakeProvider(modelId: String = "fake-model"): LLMProvider = object : LLMProvider {
        override val name: String = "Fake"
        override var model: LLMModel = LLMModel(
            id = modelId,
            displayName = "Fake $modelId",
            provider = "OpenAI",
        )

        override suspend fun sendMessageClamped(
            messages: List<LLMMessage>,
            systemPrompt: String?,
            maxTokens: Int,
            temperature: Double?,
            imageParts: List<LLMMessage.ImagePart>,
            tools: List<AgentToolDefinition>,
            thinkingLevel: ThinkingLevel,
        ): LLMResponse = LLMResponse(text = "", stopReason = "end_turn", usage = null)

        override fun streamMessageClamped(
            messages: List<LLMMessage>,
            systemPrompt: String?,
            maxTokens: Int,
            temperature: Double?,
            imageParts: List<LLMMessage.ImagePart>,
            tools: List<AgentToolDefinition>,
            thinkingLevel: ThinkingLevel,
        ): Flow<LLMStreamChunk> = emptyFlow()
    }

    @Test
    fun `ChatViewModel wires lazy host delegates before init and mapper stays pure`() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val initIdx = vm.indexOf("\n    init {")
        assertTrue("init block must exist", initIdx > 0)
        val beforeInit = vm.substring(0, initIdx)
        for (delegate in listOf("toolExecutor", "modelRouter", "titleRunner")) {
            assertTrue(
                "$delegate must be declared with by lazy before init",
                Regex("""private\s+val\s+$delegate\s*:[^=\n]+\bby\s+lazy""").containsMatchIn(beforeInit),
            )
        }
        assertTrue(beforeInit.contains("object : ChatToolHost"))
        assertTrue(beforeInit.contains("object : SessionModelRoutingHost"))
        assertTrue(beforeInit.contains("object : ChatSessionTitleHost"))

        val blockCommentOpen = "/" + "*"
        val mapperCodeLines = ProductionSources.read("ui/chat/ChatMessageEntityMapper.kt")
            .lineSequence()
            .map { it.trim() }
            .filterNot {
                it.startsWith("//") ||
                    it.startsWith("*") ||
                    it.startsWith(blockCommentOpen) ||
                    it == "private const val TAG = \"ChatViewModel\""
            }
            .toList()
        assertTrue(
            "ChatMessageEntityMapper must have zero ViewModel code references",
            mapperCodeLines.none { it.contains("ChatViewModel") },
        )
        assertTrue(
            "ChatMessageEntityMapper must not read the Room MessageEntity",
            mapperCodeLines.none { Regex("""\bMessageEntity\b""").containsMatchIn(it) },
        )
        val lifecycle = ProductionSources.read("ui/chat/ChatSessionLifecycle.kt")
        assertFalse(
            "ChatSessionLifecycle must not call ChatViewModel.promptSafe",
            lifecycle.contains("ChatViewModel.promptSafe"),
        )
        assertTrue(lifecycle.contains("ChatPromptSafety.promptSafe"))
        assertTrue(ProductionSources.read("ui/chat/ChatToolExecutor.kt").contains("internal interface ChatToolHost"))
        assertTrue(ProductionSources.read("ui/chat/SessionModelRouter.kt").contains("internal interface SessionModelRoutingHost"))
        assertTrue(ProductionSources.read("ui/chat/ChatSessionLifecycle.kt").contains("internal interface ChatSessionTitleHost"))
    }

    @Test
    fun `ChatMessageEntityMapper strips prompt tags, extracts streaming args, and formats titles`() {
        val withReminder = "Hello<system-reminder>internal note</system-reminder> World"
        assertEquals("HelloWorld", ChatMessageEntityMapper.stripSystemReminders(withReminder))
        assertEquals("Plain text", ChatMessageEntityMapper.stripSystemReminders("Plain text"))

        val withFiles = "Question\n<user-attached-files><file name=\"a.txt\"/></user-attached-files>"
        assertEquals("Question\n", ChatMessageEntityMapper.stripAttachedFilesXml(withFiles))
        val unclosedFiles = "Prompt only<user-attached-files><file"
        assertEquals("Prompt only", ChatMessageEntityMapper.stripAttachedFilesXml(unclosedFiles))

        val partialJson = "{\"file_path\": \"src/Main.kt\", \"content\": \"line1\\n\\\"quoted"
        assertEquals("src/Main.kt", ChatMessageEntityMapper.extractPartialStringValue("file_path", partialJson))
        assertEquals("line1\n\"quoted", ChatMessageEntityMapper.extractPartialStringValue("content", partialJson))
        assertNull(ChatMessageEntityMapper.extractPartialStringValue("missing", partialJson))

        assertEquals("Execute Shell", ChatMessageEntityMapper.friendlyToolTitle("shell_execute"))
        assertEquals("Question for you", ChatMessageEntityMapper.friendlyToolTitle(UserAskPromptText.TOOL_NAME))
        assertEquals("Custom Novel Tool", ChatMessageEntityMapper.friendlyToolTitle("custom_novel_tool"))

        val parsed = ChatMessageEntityMapper.parseToolParams("""{"path":"chapter1.md","count":3,"extra":null}""")
        assertEquals("chapter1.md", parsed["path"])
        assertEquals(3, parsed["count"])
        assertTrue(parsed.containsKey("extra"))
        assertNull(parsed["extra"])
        assertEquals(emptyMap<String, Any?>(), ChatMessageEntityMapper.parseToolParams("  "))
        assertEquals(emptyMap<String, Any?>(), ChatMessageEntityMapper.parseToolParams("{broken"))
    }

    @Test
    fun `ChatMessageEntityMapper toChatMessages merges tool results, folds assistant rows, and keeps errors`() {
        val cancelled = "[Cancelled by user]"
        val legacyCancelled = "[Stopped]"
        val entities = listOf(
            MessageEntity(
                id = "m1",
                sessionId = "s1",
                role = "user",
                partsJson = """[{"type":"text","value":"<system-reminder>sys</system-reminder>Hi"}]""",
                createdAt = 100L,
                sortOrder = 0,
            ),
            MessageEntity(
                id = "m2",
                sessionId = "s1",
                role = "assistant",
                partsJson = """[{"type":"toolUse","value":{"toolUseId":"t1","name":"shell_execute","description":"Run ls","input":"{\"command\":\"ls\"}"}},{"type":"toolUse","value":{"toolUseId":"t2","name":"file_read","description":"Read","input":"{}"}}]""",
                createdAt = 200L,
                sortOrder = 1,
            ),
            MessageEntity(
                id = "m3",
                sessionId = "s1",
                role = "user",
                partsJson = """[{"type":"toolResult","value":{"toolUseId":"t1","output":"ok","success":true,"snapshot":{"duration":1.25}}},{"type":"toolResult","value":{"toolUseId":"t2","output":"[Cancelled by user] aborted","success":false}}]""",
                createdAt = 300L,
                sortOrder = 2,
            ),
            MessageEntity(
                id = "m4",
                sessionId = "s1",
                role = "assistant",
                partsJson = """[{"type":"text","value":"All set"}]""",
                createdAt = 400L,
                sortOrder = 3,
            ),
            // Empty cleared carrier without errorInfo must disappear
            MessageEntity(
                id = "m5",
                sessionId = "s1",
                role = "assistant",
                partsJson = """[]""",
                createdAt = 500L,
                sortOrder = 4,
                errorInfo = null,
            ),
            // User separator so error carrier becomes its own row
            MessageEntity(
                id = "m6",
                sessionId = "s1",
                role = "user",
                partsJson = """[{"type":"text","value":"Retry"}]""",
                createdAt = 600L,
                sortOrder = 5,
            ),
            // Empty assistant row WITH errorInfo must survive
            MessageEntity(
                id = "m7",
                sessionId = "s1",
                role = "assistant",
                partsJson = """[]""",
                createdAt = 700L,
                sortOrder = 6,
                errorInfo = "HTTP 503",
            ),
        )

        val mapped = ChatMessageEntityMapper.toChatMessages(
            entities = entities.map { it.toChatStoredMessage() },
            mediaBaseDir = tempDir,
            cancelledMarker = cancelled,
            legacyCancelledMarker = legacyCancelled,
        )
        assertEquals("m1", entities[0].toChatStoredMessage().id)
        assertEquals(entities[6].errorInfo, entities[6].toChatStoredMessage().errorInfo)

        assertEquals(4, mapped.size)
        assertEquals("user", mapped[0].role)
        assertEquals("Hi", mapped[0].content)

        val folded = mapped[1]
        assertEquals("assistant", folded.role)
        assertEquals("All set", folded.content)
        assertEquals(listOf("m2", "m4"), folded.sourceDbIds)
        assertEquals(3, folded.toolBlocks.size) // t1, t2, plus text block
        assertEquals(ToolBlockStatus.SUCCESS, folded.toolBlocks[0].toolStatus)
        assertEquals(1250L, folded.toolBlocks[0].durationMs)
        assertEquals("ok", folded.toolBlocks[0].content)
        assertEquals(ToolBlockStatus.CANCELLED, folded.toolBlocks[1].toolStatus)

        assertEquals("Retry", mapped[2].content)
        assertEquals("HTTP 503", mapped[3].error)
    }

    @Test
    fun `CompactMarkerRestorer heals orphaned v1 markers to v2 and grays preceding messages`() = runBlocking {
        val session = chatRepo.createSession(modelId = "m1", title = "Compact Test")
        val raw = listOf(
            MessageEntity(id = "r1", sessionId = session.id, role = "user", partsJson = "[]", createdAt = 100L, sortOrder = 0),
            MessageEntity(id = "r2", sessionId = session.id, role = "assistant", partsJson = "[]", createdAt = 200L, sortOrder = 1),
            MessageEntity(id = "r3", sessionId = session.id, role = "user", partsJson = "[]", createdAt = 400L, sortOrder = 2),
        )
        val orphanedV1 = CompactMarkerEntity(
            id = "cm-1",
            sessionId = session.id,
            summary = "summary text",
            firstKeptSortOrder = 2,
            compactedCount = 2,
            createdAt = 300L,
            firstKeptMessageId = "missing-row",
            version = 1,
        )
        chatRepo.insertCompactMarker(orphanedV1)

        val anchor = CompactMarkerRestorer.anchorByCreatedAt(raw, 300L, setOf("r1", "r2", "r3"))
        assertEquals("r2", anchor?.id)

        val uiMessages = listOf(
            ChatMessage(id = "sys", role = "system", content = "Notice"),
            ChatMessage(id = "r1", role = "user", content = "First", sourceDbIds = listOf("r1")),
            ChatMessage(id = "merged-a", role = "assistant", content = "Reply", sourceDbIds = listOf("r2-part", "r2")),
            ChatMessage(id = "r3", role = "user", content = "After compact", sourceDbIds = listOf("r3")),
        )

        val outcome = CompactMarkerRestorer.applyGraying(
            messages = uiMessages,
            marker = orphanedV1,
            rawMessages = raw,
            historyDbIds = setOf("r1", "r2", "r3"),
            chatRepository = chatRepo,
        )

        assertNotNull(outcome.healedMarker)
        assertEquals(2, outcome.healedMarker!!.version)
        assertEquals("r2", outcome.healedMarker!!.lastCompactedMessageId)
        assertNull(outcome.healedMarker!!.firstKeptMessageId)
        assertNull(outcome.healedMarker!!.boundaryMessageId)

        // System message untouched, r1 & merged-a grayed, divider inserted right before r3
        assertEquals(5, outcome.messages.size)
        assertFalse(outcome.messages[0].isCompactedHistory)
        assertTrue(outcome.messages[1].isCompactedHistory)
        assertTrue(outcome.messages[2].isCompactedHistory)
        assertEquals("compact", outcome.messages[3].toolBlocks.single().toolName)
        assertEquals("2 messages compacted", outcome.messages[3].toolBlocks.single().content)
        assertFalse(outcome.messages[4].isCompactedHistory)

        val savedMarker = chatRepo.latestCompactMarker(session.id)
        assertEquals(2, savedMarker?.version)
        assertEquals("r2", savedMarker?.lastCompactedMessageId)
    }

    @Test
    fun `ChatSessionTitleRunner parseTitleResponse handles json, fences, partial regex, and fallback`() {
        val app = RuntimeEnvironment.getApplication()
        val host = object : ChatSessionTitleHost {
            override val context: Context = app
            override val scope: CoroutineScope = testScope
            override val chatRepository: ChatRepository = chatRepo
            override val providerRepository: ProviderRepository = providerRepo
            override val sessionId: String = "s1"
            override val realSessionId: String = "s1"
            override val activeSessionId: String = "s1"
            override val selectedGroupId: String? = null
            override val activeEntryId: String? = null
            override val currentModelId: String? = null
            override val currentProvider: LLMProvider? = null
            override var sessionTitle: String = ChatViewModel.UNTITLED_SESSION_TITLE
            override var sessionCategory: String? = null
            override fun messagesSnapshot(): List<ChatMessage> = emptyList()
        }
        val runner = ChatSessionTitleRunner(host)

        val fenced = runner.parseTitleResponse(
            "```json\n{\"title\":\"Decouple ChatVM\",\"category\":\"Work\",\"folder\":\"null\"}\n```",
        )
        assertEquals("Decouple ChatVM", fenced.title)
        assertEquals("Work", fenced.category)
        assertNull(fenced.folder)

        val brokenJson = "{\"title\": \"Draft Fixes\", \"category\": \"Dev\", trailing"
        val recovered = runner.parseTitleResponse(brokenJson)
        assertEquals("Draft Fixes", recovered.title)
        assertEquals("Dev", recovered.category)
        assertNull(recovered.folder)

        val longPlain = "X".repeat(80) + "\nsecond line"
        val plain = runner.parseTitleResponse(longPlain)
        assertEquals(50, plain.title.length)
        assertNull(plain.category)
        assertNull(plain.folder)
    }

    @Test
    fun `ChatToolExecutor enforces memory gate, records memory tools, and generates placeholders`() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val memoryRepo = MemoryRepository(File(tempDir, "mem"))
        val records = mutableListOf<MemoryToolRecord>()
        var memoryOn = true

        val host = object : ChatToolHost {
            override val context: Context = app
            override val scope: CoroutineScope = testScope
            override val sessionId: String = "s1"
            override val activeSessionId: String = "s1"
            override val realSessionId: String = "s1"
            override val fsSessionId: String = "s1"
            override val browserOwnerId: String? = null
            override val browserTabPool: BrowserTabPool = unsafeAllocate(BrowserTabPool::class.java)
            override val providerRepository: ProviderRepository = providerRepo
            override val memoryRepository: MemoryRepository = memoryRepo
            override val skillRepository: SkillRepository? = null
            override val isHelper: Boolean = false
            override val isDraft: Boolean = false
            override val allowedWritePaths: Set<String> = emptySet()
            override val memoryEnabled: Boolean get() = memoryOn
            override val currentModelHasNativeVision: Boolean = true
            override val userAskExposedThisRun: Boolean = false
            override val userAskDeferredThisRun: Boolean = false
            override val userAskBatchSnapshot: Pair<String, List<String>>? = null
            override val liveTurn: LiveTurnGuard = LiveTurnGuard()
            override val foregroundTools: ForegroundToolInterrupts = ForegroundToolInterrupts()

            override fun markUserAskAsked() {}
            override fun overlaySessionTitle(): String? = null
            override fun ensureUserAskRecovery() {}
            override fun recordApprovedConfirmation(entry: String) {}
            override fun recordMemoryToolUse(record: MemoryToolRecord) { records += record }
            override fun noteStopLateLine(toolId: String, line: String, where: String) {}
            override fun updateAssistantMessage(assistantId: String, content: String, isStreaming: Boolean, toolBlocks: List<AssistantBlock>) {}
            override suspend fun executeDelegateTask(argsJson: String, toolId: String, toolBlocks: MutableList<AssistantBlock>, assistantId: String, currentText: String): ToolExecutionResult =
                ToolExecutionResult("unused", false)
            override fun executeAgentStatus(argsJson: String): ToolExecutionResult = ToolExecutionResult("unused", false)
            override fun executeResumeAgents(argsJson: String): ToolExecutionResult = ToolExecutionResult("unused", false)
        }

        val executor = ChatToolExecutor(host)

        val writeRes = executor.execute(
            name = "memory_write",
            argsJson = """{"content":"User prefers explicit interfaces","tool_title":"Save Preference"}""",
            toolId = "tb-1",
            toolBlocks = mutableListOf(),
            assistantId = "a1",
            currentText = "",
        )
        assertTrue(writeRes.success)
        assertEquals(1, records.size)
        assertTrue(records[0].isWrite)

        val getRes = executor.execute(
            name = "memory_get",
            argsJson = """{"keywords":"explicit interfaces","tool_title":"Recall Preference"}""",
            toolId = "tb-2",
            toolBlocks = mutableListOf(),
            assistantId = "a1",
            currentText = "",
        )
        assertTrue(getRes.success)
        assertTrue(getRes.output.contains("explicit interfaces"))
        assertEquals(2, records.size)
        assertFalse(records[1].isWrite)

        memoryOn = false
        val deniedTool = executor.executeMemoryWriteTool("""{"content":"Blocked note"}""")
        assertFalse(deniedTool.success)
        assertEquals("Memory (disabled)", deniedTool.toolTitle)
        assertTrue(deniedTool.output.contains("/memory off"))
        assertEquals(2, records.size)

        val unknown = executor.execute("non_existent_tool", "{}", "tb-3", mutableListOf(), "a1", "")
        assertFalse(unknown.success)
        assertEquals("Unknown tool: non_existent_tool", unknown.output)

        assertNull(
            ChatToolExecutor.visionPlaceholderFor(
                currentModelHasNativeVision = true,
                providerRepository = providerRepo,
                context = app,
                path = "/tmp/img.png",
            ),
        )
        val noVisionNote = ChatToolExecutor.visionPlaceholderFor(
            currentModelHasNativeVision = false,
            providerRepository = providerRepo,
            context = app,
            path = "/tmp/img.png",
        )
        assertNotNull(noVisionNote)
        assertTrue(noVisionNote!!.contains("/tmp/img.png"))
    }

    @Test
    fun `SessionModelRouter resolves groups, skips unavailable members, and guards user switch`() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val session = chatRepo.createSession(modelId = "gpt-init", title = "Router Test")

        val suffix = session.id.take(8)
        val instDisabled = ProviderInstance(
            id = "inst-disabled-$suffix",
            label = "Disabled Endpoint",
            providerType = ProviderType.openAI,
            credentialType = ProviderCredential.apiKey,
            isEnabled = false,
            customBaseURL = "http://127.0.0.1:8081",
        )
        val instPrimary = ProviderInstance(
            id = "inst-primary-$suffix",
            label = "Primary Compat",
            providerType = ProviderType.openAI,
            credentialType = ProviderCredential.apiKey,
            isEnabled = true,
            customBaseURL = "http://127.0.0.1:8082",
        )
        val instBackup = ProviderInstance(
            id = "inst-backup-$suffix",
            label = "Backup Compat",
            providerType = ProviderType.openAI,
            credentialType = ProviderCredential.apiKey,
            isEnabled = true,
            customBaseURL = "http://127.0.0.1:8083",
        )
        providerRepo.addInstance(instDisabled)
        providerRepo.addInstance(instPrimary)
        providerRepo.addInstance(instBackup)

        val e1 = ModelEntry(
            providerInstanceId = instDisabled.id,
            baseModel = LLMModel(id = "model-1", displayName = "Model 1", provider = "OpenAI"),
            isCustom = true,
            uuid = "${instDisabled.id}/model-1",
        )
        val e2 = ModelEntry(
            providerInstanceId = instPrimary.id,
            baseModel = LLMModel(id = "model-2", displayName = "Model 2", provider = "OpenAI"),
            isCustom = true,
            uuid = "${instPrimary.id}/model-2",
        )
        val e3 = ModelEntry(
            providerInstanceId = instBackup.id,
            baseModel = LLMModel(id = "model-3", displayName = "Model 3", provider = "OpenAI"),
            isCustom = true,
            uuid = "${instBackup.id}/model-3",
        )
        providerRepo.addEntry(e1)
        providerRepo.addEntry(e2)
        providerRepo.addEntry(e3)

        val ce1 = providerRepo.entriesFor(instDisabled.id).first { it.baseModel.id == "model-1" }
        val ce2 = providerRepo.entriesFor(instPrimary.id).first { it.baseModel.id == "model-2" }
        val ce3 = providerRepo.entriesFor(instBackup.id).first { it.baseModel.id == "model-3" }

        val group = ModelGroup(
            id = "grp-$suffix",
            name = "Test Group",
            memberEntryIds = mutableListOf(ce1.id, ce2.id, ce3.id),
            strategy = RoutingStrategy.fallback,
        )
        providerRepo.addGroup(group)

        val failedEntries = mutableSetOf<String>()
        var triggers = 0

        val host = object : SessionModelRoutingHost {
            override val context: Context = app
            override val scope: CoroutineScope = testScope
            override val providerRepository: ProviderRepository = providerRepo
            override val chatRepository: ChatRepository = chatRepo
            override val sessionId: String = session.id
            override val realSessionId: String = session.id
            override val activeSessionId: String = session.id
            override var selectedGroupId: String? = null
            override var selectedGroupName: String = ""
            override var activeEntryId: String? = null
            override var currentModel: LLMModel? = null
            override var currentProvider: LLMProvider? = null
            override var modelName: String = ""
            override var providerName: String = ""

            override fun isEntryRecentlyFailed(entryId: String): Boolean = entryId in failedEntries
            override fun noteEntryFailed(entryId: String?) { if (entryId != null) failedEntries += entryId }
            override fun clearEntryRecentlyFailed(entryId: String) { failedEntries -= entryId }
            override fun incrementFallbackTrigger() { triggers++ }
        }

        val router = SessionModelRouter(host)
        val restored = router.restoreFromBinding("""{"type":"group","groupId":"${group.id}"}""")
        assertTrue(restored)
        assertEquals(group.id, host.selectedGroupId)
        assertEquals(ce2.id, host.activeEntryId)
        assertEquals("model-2", host.currentModel?.id)
        assertNotNull(host.currentProvider)

        val unavailable = router.unavailableGroupMembers()
        assertEquals(1, unavailable.size)
        assertTrue(unavailable[0].contains("Disabled"))

        val candidates = router.buildFallbackProviders(host.currentProvider!!)
        assertEquals(listOf(ce3.id), candidates.map { it.entryId })

        val startProvider = host.currentProvider
        val fallbackProvider = fakeProvider("model-3")
        val adopted = router.adoptLoopFallbackBinding(
            nextCandidate = FallbackCandidate(fallbackProvider, ce3.id),
            classProviderAtSend = startProvider,
            isRealModelChange = true,
        )
        assertTrue("fallback adopts binding when user did not switch mid-turn", adopted)
        assertSame(fallbackProvider, host.currentProvider)
        assertEquals(ce3.id, host.activeEntryId)
        assertEquals(1, triggers)
        var dbAfterAdopt = chatRepo.getSession(session.id)
        val bindingDeadline = System.currentTimeMillis() + 2_000
        while (dbAfterAdopt?.modelBinding?.contains("\"lastEntryId\":\"${ce3.id}\"") != true &&
            System.currentTimeMillis() < bindingDeadline
        ) {
            kotlinx.coroutines.delay(20)
            dbAfterAdopt = chatRepo.getSession(session.id)
        }
        assertTrue(dbAfterAdopt?.modelBinding?.contains("\"lastEntryId\":\"${ce3.id}\"") == true)

        // Now simulate user switching model manually after send started
        val userChosenProvider = fakeProvider("user-choice")
        host.currentProvider = userChosenProvider
        host.activeEntryId = "entry-user"
        val adoptedAfterUserSwitch = router.adoptLoopFallbackBinding(
            nextCandidate = FallbackCandidate(fakeProvider("model-2"), ce2.id),
            classProviderAtSend = fallbackProvider,
            isRealModelChange = true,
        )
        assertFalse("user mid-turn switch must prevent binding overwrite", adoptedAfterUserSwitch)
        assertSame(userChosenProvider, host.currentProvider)
        assertEquals("entry-user", host.activeEntryId)
        assertEquals(1, triggers)
    }
}
