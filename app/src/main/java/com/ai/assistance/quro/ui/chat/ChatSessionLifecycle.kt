package com.ai.assistance.quro.ui.chat

import android.content.Context
import android.util.Log
import com.ai.assistance.quro.data.db.CompactMarkerEntity
import com.ai.assistance.quro.data.db.MessageEntity
import com.ai.assistance.quro.data.model.LLMMessage
import com.ai.assistance.quro.data.model.ThinkingLevel
import com.ai.assistance.quro.data.repository.ChatRepository
import com.ai.assistance.quro.data.repository.FolderOfferFormat
import com.ai.assistance.quro.data.repository.ProviderRepository
import com.ai.assistance.quro.logging.AppLogger
import com.ai.assistance.quro.provider.LLMProvider
import com.ai.assistance.quro.provider.TitleCandidates
import com.ai.assistance.quro.sandbox.ExecutionCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Moves per-session disk directories (`attachments`, `offloads`, `workspace`,
 * `browser`) and saved browser tab snapshots from a promoted draft key to
 * the persisted real session id, terminating any shell bound to the draft dir.
 */
internal object DraftResourceMigrator {
    private const val TAG = "ChatViewModel"

    fun migrate(context: Context, fromDraft: String, toReal: String) {
        runCatching { ExecutionCoordinator.sessionDidTerminate(fromDraft) }

        val base = File(context.filesDir, "minis-sessions")
        val draftBase = File(base, fromDraft)
        if (draftBase.isDirectory) {
            val realBase = File(base, toReal).apply { mkdirs() }
            listOf("attachments", "offloads", "workspace", "browser").forEach { subdir ->
                val src = File(draftBase, subdir)
                if (!src.isDirectory) return@forEach
                val dst = File(realBase, subdir).apply { mkdirs() }
                src.listFiles()?.forEach { child ->
                    val target = File(dst, child.name)
                    runCatching {
                        if (!target.exists() && !child.renameTo(target)) {
                            copyRecursive(child, target)
                        }
                    }.onFailure {
                        Log.w(
                            TAG,
                            "migrateDraftResources: failed to move ${child.absolutePath} -> ${target.absolutePath}: ${it.message}",
                        )
                    }
                }
            }
            runCatching { draftBase.deleteRecursively() }
        }

        val tabsDir = File(context.filesDir, "browser_tabs")
        val draftTabs = File(tabsDir, "$fromDraft.json")
        if (draftTabs.exists()) {
            val realTabs = File(tabsDir, "$toReal.json")
            runCatching {
                if (!realTabs.exists()) {
                    if (!draftTabs.renameTo(realTabs)) {
                        draftTabs.copyTo(realTabs, overwrite = false)
                        draftTabs.delete()
                    }
                }
            }
        }
    }

    private fun copyRecursive(src: File, dst: File): Boolean = runCatching {
        if (src.isDirectory) {
            dst.mkdirs()
            src.listFiles()?.all { copyRecursive(it, File(dst, it.name)) } ?: true
        } else {
            src.copyTo(dst, overwrite = false)
            src.delete()
            true
        }
    }.getOrDefault(false)
}

/**
 * Phase 2.5 compact marker boundary resolution, UI graying, divider insertion,
 * and v1->v2 self-heal persistence extracted from [ChatViewModel].
 */
internal object CompactMarkerRestorer {
    private const val TAG = "ChatViewModel"

    data class Outcome(
        val messages: List<ChatMessage>,
        val healedMarker: CompactMarkerEntity?,
    )

    suspend fun applyGraying(
        messages: List<ChatMessage>,
        marker: CompactMarkerEntity,
        rawMessages: List<MessageEntity>,
        historyDbIds: Set<String>,
        chatRepository: ChatRepository,
    ): Outcome {
        val firstKeptId = (marker.firstKeptMessageId?.takeIf { it.isNotEmpty() })
            ?: (marker.boundaryMessageId?.takeIf { it.isNotEmpty() })
        val lcmId = marker.lastCompactedMessageId?.takeIf { it.isNotEmpty() }

        var insertIdx = -1
        var healedMarker: CompactMarkerEntity? = null

        fun uiIdxForDbId(dbId: String): Int =
            messages.indexOfLast { msg -> dbId in msg.sourceDbIds || msg.id == dbId }

        if (firstKeptId == null) {
            val lcmIdx = lcmId?.let { uiIdxForDbId(it) } ?: -1
            if (lcmIdx >= 0) {
                insertIdx = lcmIdx + 1
            } else {
                val heal = anchorByCreatedAt(rawMessages, marker.createdAt, historyDbIds)
                val healUiIdx = heal?.let { uiIdxForDbId(it.id) } ?: -1
                if (heal != null && healUiIdx >= 0) {
                    insertIdx = healUiIdx + 1
                    healedMarker = rewriteMarkerForHeal(marker, heal)
                    AppLogger.warning(
                        TAG,
                        "[Compact] Phase2.5 self-heal: orphaned lcmId=${lcmId?.take(8) ?: "nil"} " +
                            "→ newAnchor=${heal.id.take(8)} (createdAt=${heal.createdAt}) " +
                            "→ uiIdx=$healUiIdx insertIdx=$insertIdx",
                    )
                } else {
                    insertIdx = 0
                    AppLogger.warning(
                        TAG,
                        "[Compact] Phase2.5 unresolved (heal failed): marker.id=${marker.id.take(8)} " +
                            "lcmId=${lcmId?.take(8) ?: "nil"} — divider at top, no graying",
                    )
                }
            }
        } else {
            val bIdx = messages.indexOfFirst { msg ->
                firstKeptId in msg.sourceDbIds || msg.id == firstKeptId
            }
            if (bIdx >= 0) {
                insertIdx = bIdx
            } else {
                val heal = anchorByCreatedAt(rawMessages, marker.createdAt, historyDbIds)
                val healUiIdx = heal?.let { uiIdxForDbId(it.id) } ?: -1
                if (heal != null && healUiIdx >= 0) {
                    insertIdx = healUiIdx + 1
                    healedMarker = rewriteMarkerForHeal(marker, heal)
                    AppLogger.warning(
                        TAG,
                        "[Compact] Phase2.5 v1→v2 heal: firstKeptId=${firstKeptId.take(8)} orphaned " +
                            "→ newAnchor=${heal.id.take(8)} → uiIdx=$healUiIdx",
                    )
                } else {
                    insertIdx = 0
                    AppLogger.warning(
                        TAG,
                        "[Compact] Phase2.5 v1 unresolved (heal failed): firstKeptId=${firstKeptId.take(8)} — " +
                            "divider at top, no graying",
                    )
                }
            }
        }

        if (healedMarker != null) {
            runCatching { chatRepository.updateCompactMarker(healedMarker) }
                .onFailure { Log.w(TAG, "updateCompactMarker (self-heal) failed: ${it.message}") }
        }

        val grayed: List<ChatMessage> = if (insertIdx <= 0) {
            messages
        } else {
            messages.mapIndexed { idx, msg ->
                if (idx >= insertIdx) msg
                else if (msg.role == "system") msg
                else if (msg.isCompactedHistory) msg
                else msg.copy(isCompactedHistory = true)
            }
        }

        val compactedUICount = (0 until insertIdx.coerceIn(0, grayed.size))
            .count { grayed[it].role != "system" }
        val dividerLabel = "$compactedUICount messages compacted"
        val markerForDivider = healedMarker ?: marker
        val dividerBlock = AssistantBlock(
            id = "compact-divider-${markerForDivider.id}",
            kind = "info",
            content = dividerLabel,
            toolName = "compact",
            toolArgs = markerForDivider.summary,
        )
        val dividerMsg = ChatMessage(
            id = "compact-divider-msg-${markerForDivider.id}",
            role = "system",
            content = "",
            toolBlocks = listOf(dividerBlock),
        )
        val withDivider = grayed.toMutableList()
        withDivider.add(insertIdx.coerceIn(0, withDivider.size), dividerMsg)
        return Outcome(messages = withDivider, healedMarker = healedMarker)
    }

    internal fun anchorByCreatedAt(
        rawMessages: List<MessageEntity>,
        markerCreatedAt: Long,
        historyDbIds: Set<String>,
    ): MessageEntity? {
        return rawMessages.lastOrNull { raw ->
            raw.createdAt < markerCreatedAt &&
                (historyDbIds.isEmpty() || raw.id in historyDbIds)
        }
    }

    internal fun rewriteMarkerForHeal(
        original: CompactMarkerEntity,
        newAnchor: MessageEntity,
    ): CompactMarkerEntity {
        return original.copy(
            firstKeptSortOrder = Int.MAX_VALUE,
            boundaryMessageId = null,
            firstKeptMessageId = null,
            lastCompactedMessageId = newAnchor.id,
            uiBoundarySortOrder = null,
            version = 2,
        )
    }
}

/**
 * Narrow host port connecting session title generation & auto-grouping to
 * [ChatViewModel].
 */
internal interface ChatSessionTitleHost {
    val context: Context
    val scope: CoroutineScope
    val chatRepository: ChatRepository
    val providerRepository: ProviderRepository
    val sessionId: String
    val realSessionId: String
    val activeSessionId: String
    val selectedGroupId: String?
    val activeEntryId: String?
    val currentModelId: String?
    val currentProvider: LLMProvider?
    var sessionTitle: String
    var sessionCategory: String?

    fun messagesSnapshot(): List<ChatMessage>
}

/**
 * Session title generation, auto-grouping folder offer construction, and
 * first-message fallback title writer extracted from [ChatViewModel].
 */
internal class ChatSessionTitleRunner(
    private val host: ChatSessionTitleHost,
) {
    companion object {
        private const val TITLE_MAX_ATTEMPTS = 3
        private const val GROUP_CONTEXT_MAX = 30
        private const val GROUP_NAME_MAX = 40
        private const val GROUP_DESC_MAX = 100
    }

    internal data class TitleGenResult(
        val title: String,
        val category: String?,
        val folder: String?,
    )

    private var titleGenerationAttempts = 0
    private var titleGenerationInFlight = false

    fun generateIfNeeded() {
        val currentTitle = host.sessionTitle
        AppLogger.info(
            "TitleGen",
            "enter session=${host.realSessionId.ifEmpty { host.sessionId }} attempts=$titleGenerationAttempts/$TITLE_MAX_ATTEMPTS " +
                "inFlight=$titleGenerationInFlight currentTitle='${currentTitle.take(200)}'",
        )
        if (titleGenerationInFlight || titleGenerationAttempts >= TITLE_MAX_ATTEMPTS) {
            AppLogger.info(
                "TitleGen",
                "skip guard=${if (titleGenerationInFlight) "inFlight" else "max-attempts ($titleGenerationAttempts/$TITLE_MAX_ATTEMPTS)"}",
            )
            return
        }
        if (currentTitle != ChatViewModel.UNTITLED_SESSION_TITLE && currentTitle.isNotEmpty()) {
            AppLogger.info("TitleGen", "skip guard=title-already-set title='${currentTitle.take(200)}'")
            return
        }

        val chatRepository = host.chatRepository
        val providerRepository = host.providerRepository
        val titleSid = host.realSessionId.ifEmpty { host.sessionId }
        val primarySource = host.selectedGroupId
            ?.let { TitleCandidates.PrimarySource.Group(it, host.activeEntryId) }
            ?: host.activeEntryId?.let { TitleCandidates.PrimarySource.Entry(it) }
        val candidates = TitleCandidates.forSession(providerRepository, titleSid, primarySource, host.currentModelId)
        val lastResortProvider = if (candidates.isEmpty()) host.currentProvider else null
        AppLogger.info(
            "TitleGen",
            "candidates=${candidates.size} [${candidates.take(TitleCandidates.MAX_TRIES).joinToString { it.model.id }}]" +
                (if (lastResortProvider != null) " lastResort=${lastResortProvider.model.id}" else ""),
        )
        if (candidates.isEmpty() && lastResortProvider == null) {
            AppLogger.warning("TitleGen", "no provider available (no candidate + no current provider) — fallback-to-first-message path")
            host.scope.launch(Dispatchers.IO) {
                applyFallbackTitleFromFirstMessage("no provider available")
            }
            return
        }

        titleGenerationInFlight = true
        titleGenerationAttempts++

        val msgs = host.messagesSnapshot()
        val userMessages = msgs.filter { it.role == "user" }
        val firstUser = userMessages.firstOrNull()
        if (firstUser == null) {
            AppLogger.warning("TitleGen", "skip guard=no-user-message (nothing to summarize)")
            titleGenerationInFlight = false
            return
        }
        val userText = firstUser.content.take(200)
        val assistantTextMessages = msgs.filter { it.role == "assistant" && it.content.isNotBlank() }
        val firstAssistantText = assistantTextMessages.firstOrNull()?.content?.take(200) ?: ""
        val hasMultipleUserTurns = userMessages.size > 1
        val lastUserText = if (hasMultipleUserTurns) userMessages.lastOrNull()?.content?.take(200) ?: "" else ""
        val lastAssistantText = if (hasMultipleUserTurns) assistantTextMessages.lastOrNull()?.content?.take(200) ?: "" else ""

        host.scope.launch(Dispatchers.IO) {
            try {
                val autoGroupOn = com.ai.assistance.quro.ui.settings
                    .autoGroupingEnabled(host.context)
                var groupTitleExamples = false
                val groupContext: List<String> = if (!autoGroupOn) emptyList() else {
                    val rendered = chatRepository.listFolders()
                        .map { f -> f to ChatPromptSafety.promptSafe(f.name, GROUP_NAME_MAX) }
                        .filter { (_, n) -> n.isNotEmpty() }
                    val ambiguous = rendered
                        .groupingBy { (_, n) -> n.lowercase() }
                        .eachCount()
                        .filterValues { it > 1 }
                        .keys
                    val offered = rendered
                        .filterNot { (_, n) -> n.lowercase() in ambiguous }
                        .take(GROUP_CONTEXT_MAX)
                    val plainLines = offered.map { (f, n) ->
                        val d = f.description?.takeIf { it.isNotBlank() }
                            ?.let { ChatPromptSafety.promptSafe(it, GROUP_DESC_MAX) }
                            ?.takeIf { it.isNotEmpty() }
                        if (d != null) "\"$n\" — $d" else "\"$n\""
                    }
                    if (offered.isEmpty()) plainLines else {
                        val recent = chatRepository.recentSessionTitlesByFolder()
                        val (lines, withTitles) = FolderOfferFormat.lines(offered.map { it.first.id }, plainLines, recent)
                        groupTitleExamples = withTitles > 0
                        AppLogger.info("TitleGen", "[TitleGen] Folder offer: folders=${offered.size} withTitles=$withTitles")
                        lines
                    }
                }
                val prompt = buildString {
                    append("Based on the following conversation, generate a short title (max 6 words) that captures the topic. ")
                    append("Also pick a task category from: code, writing, research, analysis, creative, chat, math, translation, health, finance, travel, education, design, productivity, support, other.\n\n")
                    if (groupContext.isNotEmpty()) {
                        append("The user organizes chats into groups. Existing groups: [")
                        append(groupContext.joinToString("; "))
                        append("]. ")
                        if (groupTitleExamples) append(FolderOfferFormat.EXAMPLES_NOTE)
                        append("If this conversation clearly belongs to one of these groups, ")
                        append("set \"folder\" to that exact group name. ")
                        append("If it does not clearly match any group, or you are unsure, set \"folder\" to null. ")
                        append("Never invent a new group name.\n\n")
                    }
                    append("You MUST respond with valid JSON only. Example:\n")
                    if (groupContext.isEmpty()) {
                        append("{\"title\": \"Debug Login Page Issue\", \"category\": \"code\"}\n\n")
                    } else {
                        append("{\"title\": \"Debug Login Page Issue\", \"category\": \"code\", \"folder\": null}\n\n")
                    }
                    append("Conversation:\n")
                    append("User: $userText\n")
                    if (firstAssistantText.isNotEmpty()) append("Assistant: $firstAssistantText\n")
                    if (lastUserText.isNotEmpty()) append("User: $lastUserText\n")
                    if (lastAssistantText.isNotEmpty()) append("Assistant: $lastAssistantText\n")
                    append(titleLanguageDirective())
                }
                val effectiveSystemPrompt = TITLE_GEN_SYSTEM_PROMPT

                suspend fun ask(provider: LLMProvider): TitleGenResult? {
                    AppLogger.info(
                        "TitleGen",
                        "dispatch attempt=$titleGenerationAttempts provider=${provider.javaClass.simpleName} model=${provider.model.id}",
                    )
                    val titleMaxTokens = if (provider.model.supportsReasoning == true) 2048 else 100
                    val response = provider.sendMessage(
                        messages = listOf(LLMMessage(role = LLMMessage.Role.USER, content = prompt)),
                        systemPrompt = effectiveSystemPrompt,
                        maxTokens = titleMaxTokens,
                        temperature = null,
                        thinkingLevel = ThinkingLevel.OFF,
                    )

                    AppLogger.info(
                        "TitleGen",
                        "response stopReason=${response.stopReason} textLen=${response.text.length} " +
                            "raw='${response.text.take(200).replace("\n", "\\n")}'",
                    )
                    val parsed = parseTitleResponse(response.text)
                    if (parsed.title.isEmpty()) {
                        AppLogger.warning(
                            "TitleGen",
                            "outcome=no-title model=${provider.model.id} (empty / unparseable response) " +
                                "stopReason=${response.stopReason} textLen=${response.text.length}",
                        )
                        return null
                    }
                    return parsed
                }
                val parsed: TitleGenResult? = if (lastResortProvider != null) {
                    try {
                        ask(lastResortProvider)
                    } catch (e: Exception) {
                        if (e is CancellationException && TitleCandidates.isRealCancellation(e)) throw e
                        AppLogger.warning(
                            "TitleGen",
                            "outcome=exception model=${lastResortProvider.model.id} ${e.javaClass.simpleName}: ${e.message?.take(200)}",
                        )
                        null
                    }
                } else {
                    TitleCandidates.walk(
                        candidates,
                        origin = "auto",
                        pauseMs = TitleCandidates.AUTO_PAUSE_MS,
                        shouldStop = {
                            val t = chatRepository.getSession(titleSid)?.title?.trim()
                            !t.isNullOrEmpty() && t != ChatViewModel.UNTITLED_SESSION_TITLE
                        },
                    ) { entry ->
                        val p = TitleCandidates.providerFor(providerRepository, host.context, entry, host.activeSessionId)
                            ?: return@walk null
                        ask(p)
                    }
                }
                if (parsed != null) {
                    val (title, category, folderName) = parsed
                    val sid = host.realSessionId.ifEmpty { host.sessionId }
                    val storedNow = runCatching { chatRepository.getSession(sid)?.title }.getOrNull()
                    if (!SessionTitleRules.autoTitleMayReplace(storedNow, ChatViewModel.UNTITLED_SESSION_TITLE)) {
                        AppLogger.info("TitleGen", "outcome=dropped reason=title-set-meanwhile stored='${storedNow?.take(200)}'")
                        return@launch
                    }
                    chatRepository.updateSessionTitleAndCategory(sid, title, category)
                    withContext(Dispatchers.Main) {
                        host.sessionTitle = title
                        host.sessionCategory = category
                    }
                    AppLogger.info("TitleGen", "outcome=set title='$title' category='$category'")
                    if (!folderName.isNullOrEmpty()) {
                        val match = chatRepository.findFolderByName(folderName)
                            ?: chatRepository.listFolders().filter {
                                ChatPromptSafety.promptSafe(it.name, GROUP_NAME_MAX)
                                    .equals(folderName.trim(), ignoreCase = true)
                            }.singleOrNull()
                        if (match != null) {
                            val applied = chatRepository.setFolderIfUnfiled(match.id, sid)
                            AppLogger.info(
                                "TitleGen",
                                "auto-group '$folderName' -> ${match.id.take(8)} applied=$applied",
                            )
                        } else {
                            AppLogger.info(
                                "TitleGen",
                                "auto-group: model offered '$folderName' but no group matches — leaving ungrouped",
                            )
                        }
                    }
                } else {
                    // [T-titlegen-retry-not-retrying] Every candidate failed
                    titleGenerationAttempts = TITLE_MAX_ATTEMPTS
                    AppLogger.warning("TitleGen", "outcome=gave-up (all title candidates failed) — applying first-message fallback title")
                    applyFallbackTitleFromFirstMessage("all title candidates failed")
                }
            } catch (e: Exception) {
                AppLogger.warning(
                    "TitleGen",
                    "outcome=exception attempt=$titleGenerationAttempts/$TITLE_MAX_ATTEMPTS " +
                        "${e.javaClass.simpleName}: ${e.message?.take(200)}",
                )
                if (titleGenerationAttempts >= TITLE_MAX_ATTEMPTS) {
                    AppLogger.warning("TitleGen", "outcome=gave-up ($titleGenerationAttempts/$TITLE_MAX_ATTEMPTS) — applying first-message fallback title")
                    applyFallbackTitleFromFirstMessage("request failed: ${e.message?.take(200)}")
                }
            } finally {
                titleGenerationInFlight = false
                if (!isActive) {
                    AppLogger.warning(
                        "TitleGen",
                        "outcome=cancelled attempt=$titleGenerationAttempts/$TITLE_MAX_ATTEMPTS " +
                            "session=${(host.realSessionId.ifEmpty { host.sessionId }).take(8)} " +
                            "reason=scope-cancelled — applying first-message fallback",
                    )
                    withContext(NonCancellable) {
                        applyFallbackTitleFromFirstMessage("scope cancelled")
                    }
                }
            }
        }
    }

    private suspend fun applyFallbackTitleFromFirstMessage(reason: String) {
        val sidForCheck = host.realSessionId.ifEmpty { host.sessionId }
        val existing = host.chatRepository.getSession(sidForCheck)?.title?.trim()
        if (!existing.isNullOrEmpty() && existing != ChatViewModel.UNTITLED_SESSION_TITLE) {
            AppLogger.info(
                "TitleGen",
                "outcome=fallback-skipped session=${sidForCheck.take(8)} reason=already-titled",
            )
            return
        }
        val raw = host.messagesSnapshot().firstOrNull { it.role == "user" }?.content ?: ""
        val text = ChatMessageEntityMapper.stripAttachedFilesXml(raw)
        val cleaned = text.replace(Regex("\\s+"), " ").trim()
        if (cleaned.isEmpty()) {
            AppLogger.warning(
                "TitleGen",
                "outcome=fallback-unavailable session=${sidForCheck.take(8)} " +
                    "reason=first-user-message-empty-after-cleanup ($reason)",
            )
            return
        }
        val fallbackTitle = if (cleaned.length > 30) cleaned.take(30).trimEnd() + "…" else cleaned
        host.chatRepository.updateSessionTitle(sidForCheck, fallbackTitle)
        withContext(Dispatchers.Main) {
            host.sessionTitle = fallbackTitle
        }
        AppLogger.info(
            "TitleGen",
            "outcome=fallback session=${sidForCheck.take(8)} titleLen=${fallbackTitle.length} reason=$reason",
        )
    }

    internal fun parseTitleResponse(text: String): TitleGenResult {
        val cleaned = text.trim()
            .removePrefix("```json").removePrefix("```")
            .removeSuffix("```").trim()
        try {
            val json = JSONObject(cleaned)
            val title = json.optString("title", "").trim()
            val category = json.optString("category", "").trim().ifEmpty { null }
            val folder = json.optString("folder", "").trim()
                .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
            if (title.isNotEmpty()) return TitleGenResult(title, category, folder)
        } catch (_: Exception) {}
        val titleMatch = Regex("\"title\"\\s*:\\s*\"([^\"]+)\"").find(cleaned)
        val catMatch = Regex("\"category\"\\s*:\\s*\"([^\"]+)\"").find(cleaned)
        val folderMatch = Regex("\"folder\"\\s*:\\s*\"([^\"]+)\"").find(cleaned)
        if (titleMatch != null) {
            return TitleGenResult(
                titleMatch.groupValues[1].trim(),
                catMatch?.groupValues?.getOrNull(1)?.trim(),
                folderMatch?.groupValues?.getOrNull(1)?.trim()
                    ?.takeIf { !it.equals("null", ignoreCase = true) },
            )
        }
        val firstLine = cleaned.lines().firstOrNull()?.trim() ?: ""
        return TitleGenResult(firstLine.take(50), null, null)
    }
}
