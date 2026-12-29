package com.ai.assistance.quro.architecture

import com.ai.assistance.quro.ProductionSources
import com.ai.assistance.quro.agent.jobs.HelperRunner
import com.ai.assistance.quro.agent.jobs.SubAgentBubble
import com.ai.assistance.quro.agent.jobs.SubAgentToolBlock
import com.ai.assistance.quro.data.session.SessionRuntime
import com.ai.assistance.quro.data.session.SessionRuntimePort
import com.ai.assistance.quro.prefs.AppearanceKeys
import com.ai.assistance.quro.provider.AutoRetryDelays
import com.ai.assistance.quro.sandbox.mirror.MirrorCatalog
import com.ai.assistance.quro.sandbox.mirror.MirrorCategory
import com.ai.assistance.quro.service.ToolPresentation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [T-layer-decouple] Guards the reverse dependencies this round cut:
 * data / config / sandbox / deeplink / i18n / notification / service / speech /
 * agent / backup / browser must not import chat UI, and the collab screens
 * must not open AppDatabase.
 */
class LayerBoundaryTest {

    private val allowedTops = setOf("ui", "debug", "webapp")
    private val allowedFiles = setOf("MinisApp.kt", "MainActivity.kt")

    @Test
    fun `cut reverse edges no longer mention ui packages`() {
        val files = listOf(
            "data/session/SessionDeleter.kt",
            "data/session/SessionRuntime.kt",
            "data/repository/ChatRepository.kt",
            "data/repository/SessionSearch.kt",
            "data/repository/FolderOfferFormat.kt",
            "config/ConfigBuiltins.kt",
            "config/collections/ThinkingRulesCollection.kt",
            "sandbox/offload/BrowserCliPools.kt",
            "sandbox/PRootKernel.kt",
            "sandbox/mirror/MirrorRuntime.kt",
            "deeplink/DeepLinkHandler.kt",
            "i18n/LocaleWrap.kt",
            "notification/BackgroundTurnOutcome.kt",
            "speech/TextToSpeechManager.kt",
            "speech/VoiceTextSanitizer.kt",
            "speech/correction/CorrectionFallback.kt",
            "speech/correction/CorrectionStrategy.kt",
            "speech/correction/VoiceCorrection.kt",
            "service/AgentNotificationContent.kt",
            "service/ToolOverlayController.kt",
            "service/ToolPresentation.kt",
            "agent/ToolLoopDetector.kt",
            "agent/jobs/HelperRunner.kt",
            "backup/BackupImporter.kt",
            "browser/BrowserUseManager.kt",
            "scheduled/ScheduledAgentRunner.kt",
            "provider/TitleCandidates.kt",
        )
        files.forEach { rel ->
            val src = ProductionSources.read(rel)
            src.lineSequence().forEachIndexed { index, line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) return@forEachIndexed
                assertFalse("$rel:${index + 1} still references UI", trimmed.contains("com.ai.assistance.quro.ui."))
                assertFalse("$rel:${index + 1} still references ChatViewModelStore", trimmed.contains("ChatViewModelStore"))
            }
        }
    }

    @Test
    fun `non ui packages do not grow new ui imports`() {
        val root = ProductionSources.mainRoot()!!
        val offenders = mutableListOf<String>()
        ProductionSources.allKotlinFiles().forEach { file ->
            val rel = file.relativeTo(root).path.replace('\\', '/')
            val top = rel.substringBefore('/')
            if (top in allowedTops || rel in allowedFiles) return@forEach
            file.readLines().forEachIndexed { index, line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) return@forEachIndexed
                if (trimmed.contains("com.ai.assistance.quro.ui.") || trimmed.contains("ChatViewModelStore")) {
                    offenders += "$rel:${index + 1}"
                }
            }
        }
        assertTrue("reverse UI imports: $offenders", offenders.isEmpty())
    }

    @Test
    fun `novel collab screens no longer open AppDatabase`() {
        listOf(
            "ui/novel/NovelTaskBoardScreen.kt",
            "ui/novel/NovelCollabDetailScreen.kt",
        ).forEach { rel ->
            val src = ProductionSources.read(rel)
            assertFalse(rel, src.contains("AppDatabase"))
            assertTrue(rel, src.contains("CollabFeed."))
        }
        listOf(
            "ui/novel/NovelWorksScreen.kt",
            "ui/chat/ChatViewModel.kt",
            "ui/settings/backup/BackupViewModel.kt",
        ).forEach { rel ->
            val src = ProductionSources.read(rel)
            assertFalse("$rel still opens AppDatabase", src.contains("AppDatabase"))
        }
        assertTrue(
            ProductionSources.read("ui/novel/NovelWorksScreen.kt").contains("CollabFeed.carryOverCount"),
        )
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("CollabFeed.findTaskForChild(context"))
        assertTrue(vm.contains("CollabFeed.grantedToolsForResume(context"))
        assertFalse("ChatViewModel must not call CollabFeed.dao", vm.contains("CollabFeed.dao("))
        assertTrue(
            ProductionSources.read("ui/settings/backup/BackupViewModel.kt")
                .contains("BackupImporter.open(getApplication())"),
        )
    }

    @Test
    fun `appearance keys stay aligned with the settings screen`() {
        val screen = ProductionSources.read("ui/settings/AppearanceScreen.kt")
        val keys = ProductionSources.read("prefs/AppearanceKeys.kt")
        listOf(
            "PREF_APPEARANCE" to AppearanceKeys.PREF_APPEARANCE,
            "KEY_RETURN_KEY_BEHAVIOR" to AppearanceKeys.KEY_RETURN_KEY_BEHAVIOR,
            "KEY_FOLD_TOOLS" to AppearanceKeys.KEY_FOLD_TOOLS,
            "KEY_LANGUAGE" to AppearanceKeys.KEY_LANGUAGE,
            "KEY_LAUNCH_SESSION" to AppearanceKeys.KEY_LAUNCH_SESSION,
        ).forEach { (name, value) ->
            assertTrue(screen.contains("const val $name = \"$value\""))
            assertTrue(keys.contains("const val $name = \"$value\""))
        }
        assertEquals("chat.confirmBeforeStopping", AppearanceKeys.KEY_CONFIRM_BEFORE_STOPPING)
        assertEquals(true, AppearanceKeys.FOLD_TOOLS_DEFAULT)
    }

    @After
    fun rebindChatRuntime() {
        runCatching {
            SessionRuntime.bind(com.ai.assistance.quro.ui.chat.ChatSessionRuntime)
        }
    }

    @Test
    fun `session runtime fails closed until bound`() {
        // A previous test may have loaded ChatViewModelStore, which binds.
        // The unbound path is still the contract when nothing has bound yet.
        if (!SessionRuntime.isBound()) {
            try {
                SessionRuntime.release("missing")
                fail("unbound release must throw")
            } catch (e: IllegalStateException) {
                assertTrue(e.message!!.contains("not bound"))
            }
        }
        val released = mutableListOf<String>()
        SessionRuntime.bind(object : SessionRuntimePort {
            override fun release(sessionId: String) { released += sessionId }
            override val activeSessionId: String? = "sid-1"
            override fun liveBrowserTabPool(sessionId: String) = null
        })
        SessionRuntime.release("abc")
        assertEquals(listOf("abc"), released)
        assertEquals("sid-1", SessionRuntime.activeSessionId)
    }

    @Test
    fun `tool presentation titles stay stable`() {
        assertEquals("Execute Shell", ToolPresentation.friendlyTitle("shell_execute"))
        assertEquals("OAO", ToolPresentation.friendlyTitle(null))
        assertEquals("Custom Tool", ToolPresentation.friendlyTitle("custom_tool"))
        assertEquals(0xFF2C2C2E.toInt(), ToolPresentation.OVERLAY_LOGO_DISC_COLOR)
    }

    @Test
    fun `retry ladder stays 1 2 4`() {
        assertTrue(AutoRetryDelays.SEC.contentEquals(intArrayOf(1, 2, 4)))
    }

    @Test
    fun `mirror catalog keys stay stable`() {
        assertEquals("etc/apk/repositories", MirrorCategory.ALPINE.configPath)
        assertEquals("etc/pip/pip.conf", MirrorCategory.PIP.configPath)
        assertEquals("root/.npmrc", MirrorCategory.NPM.configPath)
        assertEquals("alpine.tuna", MirrorCatalog.findById("alpine.tuna")!!.id)
        assertEquals(MirrorCategory.PIP, MirrorCatalog.categoryFromKey("pip"))
    }

    @Test
    fun `helper snapshot still maps timeout to failed`() {
        val snap = HelperRunner.lastToolSnapshot(
            listOf(
                SubAgentBubble(
                    role = "assistant",
                    toolBlocks = listOf(
                        SubAgentToolBlock("tool_use", "TIMEOUT", "shell_execute", "", "x"),
                    ),
                ),
            ),
        )!!
        assertEquals("failed", snap.status)
    }

    @Test
    fun `kernel boot applies mirrors without the settings view model`() {
        val kernel = ProductionSources.read("sandbox/PRootKernel.kt")
        assertTrue(kernel.contains("MirrorRuntime.applyAllActiveMirrors(context)"))
        assertTrue(kernel.contains("MirrorRuntime.autoDetectOnceIfNeeded(context)"))
        assertFalse(kernel.contains("MirrorSpeedTestViewModel"))
    }

    @Test
    fun `ui layer does not touch ChatDao AppDatabase or raw dao handles`() {
        val root = ProductionSources.mainRoot()!!
        val uiDir = java.io.File(root, "ui")
        val daoCall = Regex("""\b(?:dao|agentRuntimeDao)\b\s*(?:\.|\()|\.(?:dao|agentRuntimeDao)\b""")
        val bad = mutableListOf<String>()
        uiDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
            val code = stripKotlinComments(f.readText())
            val rel = f.relativeTo(root).path
            if (code.contains("com.ai.assistance.quro.data.db.ChatDao")) bad += "$rel (ChatDao import)"
            if (code.contains("com.ai.assistance.quro.data.db.AppDatabase")) bad += "$rel (AppDatabase import)"
            if (code.contains("CollabFeed.dao(")) bad += "$rel (CollabFeed.dao call)"
            if (daoCall.containsMatchIn(code)) bad += "$rel (.dao access)"
        }
        assertTrue("UI layer direct DAO/DB access: $bad", bad.isEmpty())
    }

    @Test
    fun `core novel stays isolated from MinisApp debug ui Compose and DAOs`() {
        val root = ProductionSources.mainRoot()!!
        val novelDir = java.io.File(root, "core/novel")
        val forbiddenImports = listOf(
            "import com.ai.assistance.quro.MinisApp",
            "import com.ai.assistance.quro.debug.",
            "import com.ai.assistance.quro.ui.",
            "import androidx.compose.",
            "import com.ai.assistance.quro.data.db.",
        )
        val bad = mutableListOf<String>()
        novelDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
            val code = stripKotlinComments(f.readText())
            val rel = f.relativeTo(root).path
            for (imp in forbiddenImports) {
                if (code.contains(imp)) bad += "$rel ($imp)"
            }
            if (Regex("""\bMinisApp\b|\bHeadlessChatRunner\b|\bChatViewModel\b|\bAppDatabase\b|\bChatDao\b""").containsMatchIn(code)) {
                bad += "$rel (forbidden host/UI symbol)"
            }
            if (Regex("""\.dao\b""").containsMatchIn(code)) {
                bad += "$rel (.dao access)"
            }
        }
        assertTrue("core/novel boundary violations: $bad", bad.isEmpty())
    }

    @Test
    fun `novel host runtime fails loudly when unbound and binds a fake port`() {
        val prior = com.ai.assistance.quro.core.novel.NovelHostRuntime.portOrNull()
        try {
            com.ai.assistance.quro.core.novel.NovelHostRuntime.resetForTest()
            assertFalse(com.ai.assistance.quro.core.novel.NovelHostRuntime.isBound())
            assertEquals(null, com.ai.assistance.quro.core.novel.NovelHostRuntime.portOrNull())
            var threw = false
            try {
                com.ai.assistance.quro.core.novel.NovelHostRuntime.port()
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue("unbound NovelHostRuntime.port() must throw", threw)

            val seen = mutableListOf<String>()
            com.ai.assistance.quro.core.novel.NovelHostRuntime.bind(
                object : com.ai.assistance.quro.core.novel.NovelHostPort {
                    override fun isSkillEnabledForSession(skillId: String, sessionId: String): Boolean {
                        seen += "check:$skillId:$sessionId"
                        return true
                    }

                    override fun setSkillSessionOverride(sessionId: String, skillId: String, enabled: Boolean) {
                        seen += "set:$sessionId:$skillId:$enabled"
                    }

                    override fun modelOptions() = emptyList<com.ai.assistance.quro.core.novel.NovelModelOption>()
                    override fun visibleEntryIds() = emptyList<String>()
                    override fun defaultPrimaryGroupId(): String? = null
                    override fun defaultModelId() = "m1"
                    override fun modelDisplayName(entryId: String): String? = null
                    override fun modelBaseId(entryId: String): String? = null
                    override suspend fun createSession(modelId: String, title: String?, memoryEnabled: Boolean, parentSessionId: String?) = "s1"
                    override suspend fun getSession(sessionId: String): com.ai.assistance.quro.core.novel.NovelSessionSnapshot? = null
                    override suspend fun loadSessionTextRows(sessionId: String) = emptyList<com.ai.assistance.quro.core.novel.NovelTurnTextRow>()
                    override suspend fun updateSessionLastMessage(sessionId: String, preview: String?, updatedAt: Long) {}
                    override suspend fun applyModelOverride(sessionId: String, modelEntryId: String?, modelGroupId: String?): String? = null
                    override suspend fun runTurn(sessionId: String, prompt: String, timeoutMs: Long) =
                        com.ai.assistance.quro.core.novel.NovelTurnOutcome(com.ai.assistance.quro.core.novel.NovelTurnStatus.COMPLETED, text = "ok")
                    override suspend fun prompt(sessionId: String, text: String, wait: Boolean, timeoutMs: Long) =
                        com.ai.assistance.quro.core.novel.NovelPromptOutcome("Running", null, false)
                    override suspend fun syncMemberModel(sessionId: String, entryId: String?, groupId: String?) {}
                },
            )
            assertTrue(com.ai.assistance.quro.core.novel.NovelHostRuntime.isBound())
            val port = com.ai.assistance.quro.core.novel.NovelHostRuntime.port()
            assertTrue(port.isSkillEnabledForSession("s", "c"))
            port.setSkillSessionOverride("c", "g", true)
            assertEquals(listOf("check:s:c", "set:c:g:true"), seen)
        } finally {
            if (prior != null) {
                com.ai.assistance.quro.core.novel.NovelHostRuntime.bind(prior)
            } else {
                com.ai.assistance.quro.core.novel.NovelHostRuntime.resetForTest()
            }
        }
    }

    private fun stripKotlinComments(src: String): String {
        val openBlock = "/" + "*"
        val closeBlock = "*" + "/"
        val out = StringBuilder(src.length)
        var i = 0
        var depth = 0
        while (i < src.length) {
            if (i + 1 < src.length && src[i] == openBlock[0] && src[i + 1] == openBlock[1]) {
                depth++
                i += 2
                continue
            }
            if (depth > 0 && i + 1 < src.length && src[i] == closeBlock[0] && src[i + 1] == closeBlock[1]) {
                depth--
                i += 2
                continue
            }
            if (depth > 0) {
                if (src[i] == '\n') out.append('\n')
                i++
                continue
            }
            if (i + 1 < src.length && src[i] == '/' && src[i + 1] == '/') {
                while (i < src.length && src[i] != '\n') i++
                continue
            }
            out.append(src[i])
            i++
        }
        return out.toString()
    }
}
