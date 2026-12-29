package com.ai.assistance.quro.ui.chat

import android.content.Context
import android.util.Base64
import android.util.Log
import com.ai.assistance.quro.agent.jobs.HelperRunner
import com.ai.assistance.quro.agent.runtime.ToolGrantHub
import com.ai.assistance.quro.agent.shell.BashismDetector
import com.ai.assistance.quro.agent.shell.BashismReminder
import com.ai.assistance.quro.agent.shell.OnDemandBash
import com.ai.assistance.quro.agent.userask.UserAskPromptText
import com.ai.assistance.quro.agent.userask.UserAskRecord
import com.ai.assistance.quro.agent.userask.UserAskRecoveryCoordinator
import com.ai.assistance.quro.agent.userask.UserAskSettings
import com.ai.assistance.quro.agent.userask.UserAskToolRunner
import com.ai.assistance.quro.agent.userask.WriteConfirmationGate
import com.ai.assistance.quro.browser.BrowserActionInput
import com.ai.assistance.quro.browser.BrowserTabPool
import com.ai.assistance.quro.core.tools.novel.NovelMemoryGraphTool
import com.ai.assistance.quro.core.tools.novel.NovelMemoryLinkTool
import com.ai.assistance.quro.core.tools.novel.NovelMemoryTextTool
import com.ai.assistance.quro.core.tools.novel.RelationGraphTool
import com.ai.assistance.quro.data.EnvVarRedactor
import com.ai.assistance.quro.data.repository.MemoryRepository
import com.ai.assistance.quro.data.repository.ProviderRepository
import com.ai.assistance.quro.data.repository.SkillRepository
import com.ai.assistance.quro.logging.AppLogger
import com.ai.assistance.quro.sandbox.ExecutionCoordinator
import com.ai.assistance.quro.sandbox.PRootKernel
import com.ai.assistance.quro.sandbox.ShellExitCode
import com.ai.assistance.quro.terminal.MinisOpenUrlBroker
import com.ai.assistance.quro.terminal.MinisUrlMarker
import com.ai.assistance.quro.tools.AgentSendTool
import com.ai.assistance.quro.tools.AgentToolSwitch
import com.ai.assistance.quro.tools.FileEditTool
import com.ai.assistance.quro.tools.FileReadTool
import com.ai.assistance.quro.tools.FileWriteTool
import com.ai.assistance.quro.tools.MemoryTools
import com.ai.assistance.quro.tools.NovelCollabTool
import com.ai.assistance.quro.tools.NovelLexiconTool
import com.ai.assistance.quro.tools.NovelPolishTools
import com.ai.assistance.quro.tools.NovelReviewTools
import com.ai.assistance.quro.tools.NovelToolRequestTool
import com.ai.assistance.quro.tools.NovelTools
import com.ai.assistance.quro.tools.ReadImageTool
import com.ai.assistance.quro.tools.ToolExecutionResult
import com.ai.assistance.quro.tools.VisionGroupResolver
import com.ai.assistance.quro.tools.novel.NovelGraphTools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Narrow host port connecting built-in tool dispatch and execution to
 * [ChatViewModel] without exposing the ViewModel's full UI or database state.
 */
internal interface ChatToolHost {
    val context: Context
    val scope: CoroutineScope
    val sessionId: String
    val activeSessionId: String
    val realSessionId: String
    val fsSessionId: String
    val browserOwnerId: String?
    val browserTabPool: BrowserTabPool
    val providerRepository: ProviderRepository
    val memoryRepository: MemoryRepository?
    val skillRepository: SkillRepository?
    val isHelper: Boolean
    val isDraft: Boolean
    val allowedWritePaths: Set<String>
    val memoryEnabled: Boolean
    val currentModelHasNativeVision: Boolean
    val userAskExposedThisRun: Boolean
    val userAskDeferredThisRun: Boolean
    val userAskBatchSnapshot: Pair<String, List<String>>?
    val liveTurn: LiveTurnGuard
    val foregroundTools: ForegroundToolInterrupts

    fun markUserAskAsked()
    fun overlaySessionTitle(): String?
    fun ensureUserAskRecovery()
    fun recordApprovedConfirmation(entry: String)
    fun recordMemoryToolUse(record: MemoryToolRecord)
    fun noteStopLateLine(toolId: String, line: String, where: String)
    fun updateAssistantMessage(
        assistantId: String,
        content: String,
        isStreaming: Boolean,
        toolBlocks: List<AssistantBlock>,
    )

    suspend fun executeDelegateTask(
        argsJson: String,
        toolId: String,
        toolBlocks: MutableList<AssistantBlock>,
        assistantId: String,
        currentText: String,
    ): ToolExecutionResult

    fun executeAgentStatus(argsJson: String): ToolExecutionResult
    fun executeResumeAgents(argsJson: String): ToolExecutionResult
}

/**
 * Built-in tool dispatcher and executor extracted from [ChatViewModel].
 * Owns write-confirmation checks, shell wrapping & bash self-heal dispatch,
 * browser artifact persistence, vision-group image descriptions, and memory
 * tool execution, while delegating sub-agent and UI-state updates through
 * [ChatToolHost].
 */
internal class ChatToolExecutor(
    private val host: ChatToolHost,
) {
    companion object {
        private const val TAG_STREAM = "ChatVMStream"
        /** Sentinel returned by the bash wrapper when bash is missing at run time,
         *  distinct from a script that legitimately exits 127 (T-bash-on-demand M5). */
        private const val BASH_MISSING_SENTINEL = 119
        private val PATH_IN_TEXT = Regex("""/[^\s，。；、)）"'`]+""")

        fun visionPlaceholderFor(
            currentModelHasNativeVision: Boolean,
            providerRepository: ProviderRepository,
            context: Context,
            path: String?,
        ): String? {
            if (currentModelHasNativeVision) return null
            val configured = VisionGroupResolver.isConfigured(providerRepository, context)
            return VisionGroupResolver.noVisionImagePlaceholder(path, visionGroupConfigured = configured)
        }
    }

    suspend fun execute(
        name: String,
        argsJson: String,
        toolId: String,
        toolBlocks: MutableList<AssistantBlock>,
        assistantId: String,
        currentText: String,
    ): ToolExecutionResult {
        // T330: tri-state permission gating moved into the offload IPC handler (OffloadGate).
        val toolTitle = try {
            JSONObject(argsJson).optString("tool_title", name)
        } catch (_: Exception) {
            name
        }

        // [T-novel-write-gate] Reject writes outside approved paths before dispatch.
        WriteConfirmationGate.check(
            name,
            argsJson,
            host.allowedWritePaths,
            userAskEnabled = if (host.isHelper) true else UserAskSettings.isEnabled(host.context),
            strictScope = host.isHelper,
            formalDraftProtection = PRootKernel.bindMounts.keys.any { it.startsWith("/var/minis/mounts/") },
        )?.let {
            return ToolExecutionResult(it, false, toolTitle = toolTitle)
        }

        return when (name) {
            FileReadTool.NAME -> {
                val result = FileReadTool.execute(argsJson, host.fsSessionId, host.context)
                if (result.success) {
                    runCatching {
                        val readPath = JSONObject(argsJson).optString("path", "")
                        if (readPath.isNotEmpty()) {
                            host.skillRepository?.skillIdFromPath(readPath)?.let { sid ->
                                host.skillRepository?.recordSkillUse(sid)
                            }
                        }
                    }
                }
                result
            }
            FileWriteTool.NAME -> FileWriteTool.execute(argsJson, host.fsSessionId, host.context).also {
                if (it.success) maybeReloadSkillsForPath(argsJson)
            }
            FileEditTool.NAME -> FileEditTool.execute(argsJson, host.fsSessionId, host.context).also {
                if (it.success) maybeReloadSkillsForPath(argsJson)
            }
            NovelTools.NAME -> NovelTools.execute(argsJson, host.fsSessionId, host.context)
            NovelReviewTools.NAME -> NovelReviewTools.execute(argsJson, host.fsSessionId, host.context)
            NovelPolishTools.NAME -> NovelPolishTools.execute(argsJson, host.fsSessionId, host.context)
            NovelLexiconTool.NAME -> NovelLexiconTool.execute(argsJson, host.fsSessionId, host.context)
            NovelCollabTool.NAME -> NovelCollabTool.execute(argsJson, host.activeSessionId, host.context)
            NovelToolRequestTool.NAME -> {
                val req = NovelToolRequestTool.parse(argsJson)
                if (req == null) {
                    ToolExecutionResult(
                        "Error: name at least one tool in `tools` (skill id, MCP server id or \"browser\") or a folder under /var/minis/mounts/ in `write_paths`.",
                        false,
                        toolTitle = toolTitle,
                    )
                } else {
                    val reply = ToolGrantHub.request(host.activeSessionId, req)
                    if (reply == null) {
                        ToolExecutionResult(
                            "Not sent: the lead is not listening (the app was restarted). Finish with what you have and list what was missing under open questions.",
                            false,
                            toolTitle = toolTitle,
                        )
                    } else {
                        ToolExecutionResult(reply, !reply.startsWith("Not sent"), toolTitle = toolTitle)
                    }
                }
            }
            NovelMemoryTextTool.NAME -> NovelMemoryTextTool.execute(argsJson, host.fsSessionId, host.context)
            NovelMemoryLinkTool.NAME -> NovelMemoryLinkTool.execute(argsJson, host.fsSessionId, host.context)
            NovelMemoryGraphTool.NAME -> NovelMemoryGraphTool.execute(argsJson, host.fsSessionId, host.context)
            RelationGraphTool.NAME -> RelationGraphTool.execute(argsJson, host.fsSessionId, host.context)
            NovelGraphTools.NAME_SAVE -> NovelGraphTools.executeSave(argsJson)
            NovelGraphTools.NAME_QUERY -> NovelGraphTools.executeQuery(argsJson)
            AgentSendTool.NAME -> {
                val out = AgentSendTool.execute(argsJson, host.activeSessionId)
                ToolExecutionResult(
                    out,
                    success = runCatching { JSONObject(out).optBoolean("ok") }.getOrDefault(false),
                    toolTitle = toolTitle,
                )
            }
            ReadImageTool.NAME -> executeReadImageTool(argsJson)
            "shell_execute" -> executeShellCommand(argsJson, toolId, toolBlocks, assistantId, currentText).also {
                host.skillRepository?.requestReload("shell_execute")
            }
            "browser_use" ->
                if (AgentToolSwitch.BROWSER.isEnabled(host.context)) {
                    executeBrowserUseTool(argsJson)
                } else {
                    toolDisabledResult("browser_use")
                }
            "memory_write" -> executeMemoryWriteTool(argsJson)
            HelperRunner.TOOL_NAME,
            HelperRunner.LEGACY_TOOL_NAME,
            HelperRunner.LEGACY_STATUS_TOOL_NAME ->
                if (AgentToolSwitch.AGENTS.isEnabled(host.context)) {
                    val action = try {
                        JSONObject(argsJson).optString("action", "").trim().lowercase()
                    } catch (_: Exception) {
                        ""
                    }
                    val isLegacyStatus = name == HelperRunner.LEGACY_STATUS_TOOL_NAME
                    when {
                        action == "resume" -> host.executeResumeAgents(argsJson)
                        action == "status" || action == "steer" || action == "cancel" ||
                            (isLegacyStatus && action.isEmpty()) -> host.executeAgentStatus(argsJson)
                        else -> host.executeDelegateTask(argsJson, toolId, toolBlocks, assistantId, currentText)
                    }
                } else {
                    ToolExecutionResult(
                        HelperRunner.rejectionJson(
                            "tools_disabled",
                            "Agents are turned off in this app's settings; delegate_task cannot be used. " +
                                "Do not try it again in this conversation.",
                        ),
                        false,
                    )
                }
            "memory_get" -> executeMemoryGetTool(argsJson)
            UserAskPromptText.TOOL_NAME -> if (!host.userAskExposedThisRun) {
                ToolExecutionResult(UserAskPromptText.NOT_AVAILABLE, false, toolTitle = "")
            } else if (host.userAskDeferredThisRun) {
                host.markUserAskAsked()
                UserAskToolRunner.executeDeferred(
                    argsJson = argsJson,
                    toolCallId = toolId,
                    sessionId = host.activeSessionId,
                    sessionTitle = host.overlaySessionTitle(),
                    beforeShow = { ask ->
                        host.ensureUserAskRecovery()
                        val snap = host.userAskBatchSnapshot
                        UserAskRecoveryCoordinator.saveNew(
                            UserAskRecord(
                                ask = ask,
                                assistantPartsJson = snap?.first,
                                siblingToolUseIds = snap?.second?.filter { it != toolId } ?: emptyList(),
                            ),
                        )
                    },
                )
            } else {
                UserAskToolRunner.execute(
                    argsJson = argsJson,
                    toolCallId = toolId,
                    sessionId = host.activeSessionId,
                    sessionTitle = host.overlaySessionTitle(),
                    timeoutMinutes = UserAskSettings.timeoutMinutes(host.context),
                    beforeShow = { ask ->
                        host.ensureUserAskRecovery()
                        val snap = host.userAskBatchSnapshot
                        UserAskRecoveryCoordinator.saveNew(
                            UserAskRecord(
                                ask = ask,
                                assistantPartsJson = snap?.first,
                                siblingToolUseIds = snap?.second?.filter { it != toolId } ?: emptyList(),
                            ),
                        )
                    },
                ).also { recordApprovedConfirmations(argsJson, it.output) }
            }
            else -> ToolExecutionResult("Unknown tool: $name", false)
        }
    }

    /**
     * [T-novel-write-gate] Extract approved questions and absolute paths from
     * `user_ask` confirm results so [WriteConfirmationGate] recognizes them.
     */
    private fun recordApprovedConfirmations(argsJson: String, resultJson: String) {
        runCatching {
            val questions = JSONObject(argsJson).optJSONArray("questions") ?: return@runCatching
            val results = JSONObject(resultJson).optJSONArray("results") ?: return@runCatching
            for (i in 0 until results.length()) {
                val entry = results.optJSONObject(i) ?: continue
                if (entry.optString("status", "") != "approved") continue
                val idx = entry.optInt("i", -1)
                if (idx < 0 || idx >= questions.length()) continue
                val question = questions.optJSONObject(idx)?.optString("question", "")?.trim()
                if (!question.isNullOrEmpty()) {
                    host.recordApprovedConfirmation(question)
                    for (m in PATH_IN_TEXT.findAll(question)) {
                        val p = m.value.trimEnd('，', '。', '；', '、', '）', ')', '」', '』', '"', '\'', '`')
                        if (p.length > 1) host.recordApprovedConfirmation(p)
                    }
                }
            }
        }
    }

    /**
     * [T-android-vision-group / GH#182] Placeholder text for an image the CURRENT
     * main model can't natively see, carried on the outgoing image part and
     * substituted by the provider's T264 branch.
     */
    fun visionPlaceholderFor(path: String?): String? =
        Companion.visionPlaceholderFor(
            currentModelHasNativeVision = host.currentModelHasNativeVision,
            providerRepository = host.providerRepository,
            context = host.context,
            path = path,
        )

    private suspend fun executeReadImageTool(argsJson: String): ToolExecutionResult {
        val base = ReadImageTool.execute(argsJson, host.fsSessionId, host.context)
        val customPrompt = try {
            JSONObject(argsJson).optString("prompt", "").trim().ifEmpty { null }
        } catch (_: Exception) {
            null
        }
        if (!base.success || base.imageData == null) return base
        if (host.currentModelHasNativeVision) {
            return if (customPrompt != null) {
                base.copy(output = base.output + "\n\n[Requested focus: " + customPrompt + "]")
            } else {
                base
            }
        }

        val bytes = base.imageData
        val mime = base.imageMimeType ?: "image/jpeg"
        val result = VisionGroupResolver.describe(
            repo = host.providerRepository,
            context = host.context,
            imageData = bytes,
            mimeType = mime,
            seed = kotlin.math.abs(argsJson.hashCode()),
            customPrompt = customPrompt,
            sessionId = host.activeSessionId,
            onAttempt = { a ->
                Log.i(
                    "VisionGroup",
                    "[Vision] attempt ${a.index}/${a.total} via ${a.modelName}",
                )
            },
        )
        val framed = when (result) {
            is VisionGroupResolver.VisionResult.Success ->
                VisionGroupResolver.framedDescription(
                    result,
                    VisionGroupResolver.groupName(host.providerRepository),
                    question = customPrompt,
                )
            is VisionGroupResolver.VisionResult.Failure ->
                VisionGroupResolver.failureText(result.reason)
        }
        return base.copy(
            output = base.output + "\n\n" + framed,
            imageData = null,
            imageMimeType = null,
        )
    }

    private fun maybeReloadSkillsForPath(argsJson: String) {
        runCatching {
            val path = JSONObject(argsJson).optString("path", "")
            if (path.contains("/skills/") && path.endsWith("SKILL.md")) {
                host.skillRepository?.requestReload("file_write", force = true)
            }
        }
    }

    private fun stoppedBeforeStart(
        toolBlocks: MutableList<AssistantBlock>,
        toolId: String,
        toolTitle: String,
        phase: String,
    ): ToolExecutionResult {
        val idx = toolBlocks.indexOfFirst { it.id == toolId }
        if (idx >= 0) toolBlocks[idx] = toolBlocks[idx].copy(content = "")
        AppLogger.info(TAG_STREAM, "[stop-tool] shell ${toolId.take(16)} stopped $phase - command not run")
        return ToolExecutionResult(
            ExecutionCoordinator.NOT_STARTED_OUTPUT + "\n\n" + ForegroundToolInterrupts.INTERRUPTED_RESULT,
            false,
            toolTitle = toolTitle,
        )
    }

    private fun wrapForBash(script: String): String {
        val normalized = if (script.endsWith("\n")) script else script + "\n"
        val b64 = Base64.encodeToString(normalized.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "( command -v bash >/dev/null 2>&1 || exit $BASH_MISSING_SENTINEL; " +
            "printf %s '$b64' | base64 -d > /tmp/.minis-exec-\$\$.sh && " +
            "bash /tmp/.minis-exec-\$\$.sh; rc=\$?; rm -f /tmp/.minis-exec-\$\$.sh; exit \$rc )"
    }

    private suspend fun executeShellCommand(
        argsJson: String,
        toolId: String,
        toolBlocks: MutableList<AssistantBlock>,
        assistantId: String,
        currentText: String,
    ): ToolExecutionResult {
        return try {
            val args = JSONObject(argsJson)
            var command = args.optString("command", "")
            val timeoutSec = args.optInt("timeout", 900).coerceIn(1, ChatViewModel.SHELL_TIMEOUT_MAX_SEC)
            val delaySec = args.optInt("delay", 0).coerceAtLeast(0)
            val toolTitle = args.optString("tool_title", "shell_execute")
            val approvedWritePaths = host.allowedWritePaths

            if (command.isBlank()) {
                return ToolExecutionResult("Error: 'command' is required", false, toolTitle = toolTitle)
            }

            if (delaySec > 0) {
                for (remaining in delaySec downTo 1) {
                    if (host.foregroundTools.isInterrupted(toolId)) {
                        return stoppedBeforeStart(toolBlocks, toolId, toolTitle, "during its ${delaySec}s delay")
                    }
                    val idx = toolBlocks.indexOfFirst { it.id == toolId }
                    if (idx >= 0) {
                        val mm = remaining / 60
                        val ss = remaining % 60
                        val countdown = if (mm > 0) String.format("%d:%02d", mm, ss) else "${ss}s"
                        toolBlocks[idx] = toolBlocks[idx].copy(content = "⏳ Waiting $countdown before executing...")
                        withContext(Dispatchers.Main) {
                            host.updateAssistantMessage(assistantId, currentText, true, toolBlocks)
                        }
                    }
                    delay(1000)
                }
                val idx = toolBlocks.indexOfFirst { it.id == toolId }
                if (idx >= 0) {
                    toolBlocks[idx] = toolBlocks[idx].copy(content = "")
                }
            }

            val dispatchSessionId = host.activeSessionId
            val stopEpoch = ExecutionCoordinator.stopEpoch(dispatchSessionId)
            if (host.foregroundTools.isInterrupted(toolId)) {
                return stoppedBeforeStart(toolBlocks, toolId, toolTitle, "before it started")
            }
            val turnGen = host.liveTurn.liveGeneration()
            Log.w(
                "ShellExecDiag",
                "executeShell dispatch=$dispatchSessionId rawSessionId=${host.sessionId} realSessionId=${host.realSessionId} isDraft=${host.isDraft} cmd=${command.take(120).replace('\n', ' ')}",
            )

            BashismDetector.ensureLoaded(host.context)
            val bashism = BashismDetector.detect(command)
            var bashReminder: String? = null
            val originalCommand = command
            var bashScript: String? = null
            if (bashism.needsBash) {
                val executor = OnDemandBash.Executor { c, t ->
                    ExecutionCoordinator.execute(
                        sessionId = dispatchSessionId,
                        command = c,
                        timeout = t,
                        fsSessionId = host.fsSessionId,
                        stopEpoch = stopEpoch,
                        approvedWritePaths = approvedWritePaths,
                    ).exitCode
                }
                when (val outcome = OnDemandBash.ensureBash(host.context, executor)) {
                    is OnDemandBash.Outcome.Available -> {
                        if (bashism.mustSwitchInterpreter) {
                            command = wrapForBash(command)
                            bashScript = originalCommand
                        }
                    }
                    is OnDemandBash.Outcome.Unavailable ->
                        bashReminder = BashismReminder.build(bashism.hits, outcome.reason)
                }
            }

            if (host.foregroundTools.isInterrupted(toolId) || ExecutionCoordinator.stoppedSince(dispatchSessionId, stopEpoch)) {
                return stoppedBeforeStart(toolBlocks, toolId, toolTitle, "while preparing bash")
            }
            var result = ExecutionCoordinator.execute(
                sessionId = dispatchSessionId,
                stopEpoch = stopEpoch,
                fsSessionId = host.fsSessionId,
                approvedWritePaths = approvedWritePaths,
                command = command,
                timeout = timeoutSec * 1000L,
                lineCallback = lc@{ rawLine ->
                    val (cleanedLine, capturedUrls) = MinisUrlMarker.extract(rawLine)
                    for (raw in capturedUrls) MinisOpenUrlBroker.offer(raw)
                    if (cleanedLine.isEmpty() && rawLine.isNotEmpty()) return@lc

                    if (turnGen != null && !host.liveTurn.isLive(turnGen)) {
                        host.noteStopLateLine(toolId, cleanedLine, "reader")
                        return@lc
                    }
                    val idx = toolBlocks.indexOfFirst { it.id == toolId }
                    if (idx >= 0) {
                        val current = toolBlocks[idx].content
                        val updated = if (current.isEmpty()) cleanedLine else "$current\n$cleanedLine"
                        val trimmed = updated.lines().takeLast(50).joinToString("\n")
                        toolBlocks[idx] = toolBlocks[idx].copy(content = trimmed)
                        host.scope.launch(Dispatchers.Main) {
                            if (turnGen != null && !host.liveTurn.isLive(turnGen)) {
                                host.noteStopLateLine(toolId, cleanedLine, "main")
                                return@launch
                            }
                            host.updateAssistantMessage(assistantId, currentText, true, toolBlocks)
                        }
                    }
                },
            )

            if ((result.exitCode == BASH_MISSING_SENTINEL ||
                    result.exitCode == (BASH_MISSING_SENTINEL shl 8)) && bashScript != null
            ) {
                OnDemandBash.markDisappeared()
                val executor = OnDemandBash.Executor { c, t ->
                    ExecutionCoordinator.execute(
                        sessionId = dispatchSessionId,
                        command = c,
                        timeout = t,
                        fsSessionId = host.fsSessionId,
                        stopEpoch = stopEpoch,
                        approvedWritePaths = approvedWritePaths,
                    ).exitCode
                }
                val healed = OnDemandBash.ensureBash(host.context, executor)
                command = if (healed is OnDemandBash.Outcome.Available) wrapForBash(bashScript!!) else bashScript!!
                result = ExecutionCoordinator.execute(
                    sessionId = dispatchSessionId,
                    command = command,
                    timeout = timeoutSec * 1000L,
                    fsSessionId = host.fsSessionId,
                    stopEpoch = stopEpoch,
                    approvedWritePaths = approvedWritePaths,
                )
            }

            val (cleanedOutput, oneShotUrls) = MinisUrlMarker.extract(result.output)
            for (raw in oneShotUrls) MinisOpenUrlBroker.offer(raw)
            val output = if (cleanedOutput.isBlank()) "(no output)" else cleanedOutput
            val withExit = if (result.exitCode != 0) ShellExitCode.ensureSuffix(output, result.exitCode) else output
            val timedOut = result.exitCode == 124

            val (redactedOut, redactHits) = EnvVarRedactor.redactIfEnabled(withExit)
            if (redactHits > 0) {
                Log.i("EnvVarRedact", "shell_execute: masked $redactHits env-var value(s) in tool result")
            }

            if (result.exitCode == 127 && bashism.mustSwitchInterpreter) {
                OnDemandBash.markDisappeared()
            }
            val withBashReminder = bashReminder?.let { rem ->
                if (result.exitCode != 0 || bashism.hasSilent) "$redactedOut\n\n$rem" else redactedOut
            } ?: redactedOut
            val withReminder = result.queueNote?.let { "$withBashReminder\n\n$it" } ?: withBashReminder

            ToolExecutionResult(
                output = withReminder,
                success = result.exitCode == 0,
                toolTitle = toolTitle,
                timedOut = timedOut,
            )
        } catch (e: Exception) {
            ToolExecutionResult("Error: ${e.message}", false)
        }
    }

    private fun toolDisabledResult(name: String): ToolExecutionResult =
        ToolExecutionResult(
            "The $name tool is disabled in this app's settings and cannot be used. " +
                "Do not try it again in this conversation; continue without it, " +
                "or tell the user it is turned off if the task requires it.",
            false,
        )

    private suspend fun executeBrowserUseTool(argsJson: String): ToolExecutionResult {
        val input = BrowserActionInput.parse(argsJson)
            ?: return ToolExecutionResult("Error: Invalid browser_use input", false)

        return try {
            val result = host.browserTabPool.execute(input, owner = host.browserOwnerId)
            val toolTitle = try {
                JSONObject(argsJson).optString("tool_title", "browser_use")
            } catch (_: Exception) {
                "browser_use"
            }

            BrowserArtifacts.toolResult(
                result = result,
                toolTitle = toolTitle,
                decodeBase64 = { Base64.decode(it, Base64.DEFAULT) },
                clockMs = System::currentTimeMillis,
                persist = ::persistBrowserArtifact,
            )
        } catch (e: Exception) {
            ToolExecutionResult("Error: ${e.message}", false)
        }
    }

    private fun persistBrowserArtifact(filename: String, data: ByteArray): String? =
        BrowserArtifacts.persist(host.activeSessionId, { host.context.filesDir }, filename, data)

    fun executeMemoryWriteTool(argsJson: String): ToolExecutionResult {
        val res = runMemoryWrite(
            argsJson = argsJson,
            disabledOutput = "Memory writes are disabled for this session (user toggled /memory off). Reads remain available.",
            disabledTitle = "Memory (disabled)",
        )
        return ToolExecutionResult(res.output, res.success, toolTitle = res.toolTitle)
    }

    fun executeMemoryWrite(argsJson: String): MemoryTools.ToolResult =
        runMemoryWrite(
            argsJson = argsJson,
            disabledOutput = "Memory writes are disabled for this session. Reads are still available. The user can re-enable writes via the /memory slash command.",
            disabledTitle = "",
        )

    private fun runMemoryWrite(
        argsJson: String,
        disabledOutput: String,
        disabledTitle: String,
    ): MemoryTools.ToolResult {
        val repo = host.memoryRepository ?: return MemoryTools.ToolResult("Error: Memory not available", false)
        if (!host.memoryEnabled) {
            return MemoryTools.ToolResult(disabledOutput, false, toolTitle = disabledTitle)
        }
        val result = MemoryTools.executeMemoryWrite(argsJson, repo)
        val content = try {
            JSONObject(argsJson).optString("content", "")
        } catch (_: Exception) {
            ""
        }
        host.recordMemoryToolUse(
            MemoryToolRecord(
                title = result.toolTitle,
                isWrite = true,
                preview = content.lines().firstOrNull { it.isNotBlank() }?.take(100) ?: "",
                output = result.output,
                writtenContent = content,
            ),
        )
        return result
    }

    fun executeMemoryGetTool(argsJson: String): ToolExecutionResult {
        val result = runMemoryGet(argsJson)
        return ToolExecutionResult(result.output, result.success, toolTitle = result.toolTitle)
    }

    fun executeMemoryGet(argsJson: String): MemoryTools.ToolResult =
        runMemoryGet(argsJson)

    private fun runMemoryGet(argsJson: String): MemoryTools.ToolResult {
        val repo = host.memoryRepository ?: return MemoryTools.ToolResult("Error: Memory not available", false)
        val result = MemoryTools.executeMemoryGet(argsJson, repo)
        val keywords = try {
            JSONObject(argsJson).optString("keywords", "")
        } catch (_: Exception) {
            ""
        }
        host.recordMemoryToolUse(
            MemoryToolRecord(
                title = result.toolTitle,
                isWrite = false,
                preview = if (keywords.isNotBlank()) "Search: $keywords" else result.output.take(100),
                output = result.output,
                keywords = keywords,
            ),
        )
        return result
    }

    suspend fun executeBrowserUse(argsJson: String): ChatViewModel.BrowserToolResult {
        val input = BrowserActionInput.parse(argsJson)
            ?: return ChatViewModel.BrowserToolResult(
                text = "Error: Invalid browser_use input. Required: 'action' parameter.",
                success = false,
            )

        return try {
            val result = host.browserTabPool.execute(input, owner = host.browserOwnerId)
            ChatViewModel.BrowserToolResult(
                text = result.text,
                success = result.success,
                base64Image = result.base64Image,
                imageFilePath = result.imageFilePath,
                pageURL = result.pageURL,
            )
        } catch (e: Exception) {
            ChatViewModel.BrowserToolResult(text = "Error: ${e.message}", success = false)
        }
    }
}
