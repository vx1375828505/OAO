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
        assertTrue(
            ProductionSources.read("ui/chat/ChatViewModel.kt").contains("CollabFeed.dao(context)"),
        )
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
}
