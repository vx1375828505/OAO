package com.ai.assistance.quro.core.novel

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.ai.assistance.quro.core.novel.graph.RelationGraphGenerator
import com.ai.assistance.quro.core.novel.handoff.HandoffRuntime
import com.ai.assistance.quro.core.novel.room.RoomRuntime
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * [T-layer-decouple] Real execution tests verifying `core/novel` entry points
 * run cleanly against an in-memory [NovelHostPort] without requiring `MinisApp`,
 * `HeadlessChatRunner`, or Room.
 */
@RunWith(RobolectricTestRunner::class)
class NovelHostPortTest {

    private var priorPort: NovelHostPort? = null
    private lateinit var context: Context

    @Before
    fun setUp() {
        priorPort = NovelHostRuntime.portOrNull()
        context = ApplicationProvider.getApplicationContext()
        NovelHostRuntime.resetForTest()
    }

    @After
    fun tearDown() {
        val prev = priorPort
        if (prev != null) {
            NovelHostRuntime.bind(prev)
        } else {
            NovelHostRuntime.resetForTest()
        }
    }

    @Test
    fun `supervisor mode packs and graph generator degrade cleanly when unbound`() {
        assertFalse(NovelSupervisorMode.isOn(context, "s-1"))
        val pack = NovelPacks.ALL.first()
        assertEquals(0, NovelPacks.applyToSession(context, File(context.cacheDir, "p"), "s-1", listOf(pack)))
        assertFalse(RelationGraphGenerator.start(context, "work-unbound", "书名"))
    }

    @Test
    fun `handoff packs create session override model and dispatch prompt via NovelHostPort`() = runBlocking {
        val created = mutableListOf<Triple<String, String?, Boolean>>()
        val overrides = mutableListOf<Triple<String, String?, String?>>()
        val prompts = mutableListOf<Triple<String, String, Boolean>>()

        NovelHostRuntime.bind(
            object : FakeNovelHostPort() {
                override fun modelDisplayName(entryId: String) = if (entryId == "entry-b") "模型乙" else null
                override fun modelBaseId(entryId: String) = if (entryId == "entry-b") "claude-sonnet" else null
                override suspend fun getSession(sessionId: String) =
                    NovelSessionSnapshot(id = sessionId, title = "第一章", modelId = "model-a", memoryEnabled = true)

                override suspend fun loadSessionTextRows(sessionId: String) = listOf(
                    NovelTurnTextRow(role = "user", text = "写个开头"),
                    NovelTurnTextRow(role = "assistant", text = "开头写好了", modelDisplayName = "模型甲"),
                )

                override suspend fun createSession(modelId: String, title: String?, memoryEnabled: Boolean, parentSessionId: String?): String {
                    created += Triple(modelId, title, memoryEnabled)
                    return "target-session-1"
                }

                override suspend fun applyModelOverride(sessionId: String, modelEntryId: String?, modelGroupId: String?): String? {
                    overrides += Triple(sessionId, modelEntryId, modelGroupId)
                    return "模型乙"
                }

                override suspend fun prompt(sessionId: String, text: String, wait: Boolean, timeoutMs: Long): NovelPromptOutcome {
                    prompts += Triple(sessionId, text, wait)
                    return NovelPromptOutcome("Running", null, false)
                }
            },
        )

        val targetId = HandoffRuntime.handoff(context, "src-1", "entry-b")
        assertEquals("target-session-1", targetId)
        assertEquals(listOf(Triple("claude-sonnet", "第一章 · 接力", true)), created)
        assertEquals(listOf(Triple("target-session-1", "entry-b", null)), overrides)
        // Prompt launch happens on HandoffRuntime's background scope; wait briefly for delivery.
        repeat(20) {
            if (prompts.isNotEmpty()) return@repeat
            delay(25)
        }
        assertEquals(1, prompts.size)
        assertEquals("target-session-1", prompts.single().first)
        assertFalse(prompts.single().third)
    }

    @Test
    fun `graph generator and supervisor skills and room model options execute through NovelHostPort`() = runBlocking {
        val skillStates = mutableMapOf<Pair<String, String>, Boolean>()
        NovelHostRuntime.bind(
            object : FakeNovelHostPort() {
                override fun isSkillEnabledForSession(skillId: String, sessionId: String): Boolean =
                    skillStates[sessionId to skillId] == true

                override fun setSkillSessionOverride(sessionId: String, skillId: String, enabled: Boolean) {
                    skillStates[sessionId to skillId] = enabled
                }

                override fun modelOptions() = listOf(
                    NovelModelOption("e1", "Model One", "OpenAI"),
                )

                override suspend fun createSession(modelId: String, title: String?, memoryEnabled: Boolean, parentSessionId: String?): String =
                    "graph-session-1"

                override suspend fun runTurn(sessionId: String, prompt: String, timeoutMs: Long): NovelTurnOutcome {
                    return NovelTurnOutcome(NovelTurnStatus.COMPLETED, text = "生成完成：$sessionId")
                }
            },
        )

        NovelPacks.applyToSession(context, context.cacheDir, "s-novel", listOf(NovelPacks.ALL.first()))
        assertTrue(NovelPacks.ALL.first().skillIds.all { skillStates["s-novel" to it] == true })

        NovelHostRuntime.port().setSkillSessionOverride("s-novel", NovelSupervisorMode.SKILL_ID, true)
        assertTrue(NovelSupervisorMode.isOn(context, "s-novel"))

        val options = RoomRuntime.modelOptions(context)
        assertEquals(1, options.size)
        assertEquals("e1", options.single().entryId)
        assertEquals("Model One", options.single().name)

        val workId = "work-fake-port-test"
        assertTrue(RelationGraphGenerator.start(context, workId, "测试小说"))
        repeat(40) {
            if (RelationGraphGenerator.states.value[workId] is RelationGraphGenerator.State.Done) return@repeat
            delay(25)
        }
        val state = RelationGraphGenerator.states.value[workId]
        assertNotNull(state)
        assertTrue("expected Done state but was $state", state is RelationGraphGenerator.State.Done)
        RelationGraphGenerator.dismiss(workId)
    }

    private open class FakeNovelHostPort : NovelHostPort {
        override fun isSkillEnabledForSession(skillId: String, sessionId: String) = false
        override fun setSkillSessionOverride(sessionId: String, skillId: String, enabled: Boolean) {}
        override fun modelOptions(): List<NovelModelOption> = emptyList()
        override fun visibleEntryIds(): List<String> = emptyList()
        override fun defaultPrimaryGroupId(): String? = null
        override fun defaultModelId(): String = "default-model"
        override fun modelDisplayName(entryId: String): String? = null
        override fun modelBaseId(entryId: String): String? = null
        override suspend fun createSession(modelId: String, title: String?, memoryEnabled: Boolean, parentSessionId: String?): String = "s"
        override suspend fun getSession(sessionId: String): NovelSessionSnapshot? = null
        override suspend fun loadSessionTextRows(sessionId: String): List<NovelTurnTextRow> = emptyList()
        override suspend fun updateSessionLastMessage(sessionId: String, preview: String?, updatedAt: Long) {}
        override suspend fun applyModelOverride(sessionId: String, modelEntryId: String?, modelGroupId: String?): String? = null
        override suspend fun runTurn(sessionId: String, prompt: String, timeoutMs: Long) =
            NovelTurnOutcome(NovelTurnStatus.COMPLETED)

        override suspend fun prompt(sessionId: String, text: String, wait: Boolean, timeoutMs: Long) =
            NovelPromptOutcome("Completed", null, false)

        override suspend fun syncMemberModel(sessionId: String, entryId: String?, groupId: String?) {}
    }
}
