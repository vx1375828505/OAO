package com.ai.assistance.quro.ui.chat

import android.content.Context
import com.ai.assistance.quro.agent.jobs.AgentJobOrigin
import com.ai.assistance.quro.agent.jobs.AgentJobRegistry
import com.ai.assistance.quro.agent.jobs.AgentJobState
import com.ai.assistance.quro.agent.jobs.AgentJobTarget
import com.ai.assistance.quro.agent.jobs.AgentJobThen
import com.ai.assistance.quro.agent.jobs.AgentJobTrigger
import com.ai.assistance.quro.agent.jobs.HelperConfig
import com.ai.assistance.quro.agent.jobs.HelperModelTier
import com.ai.assistance.quro.agent.jobs.HelperRunner
import com.ai.assistance.quro.agent.runtime.AgentDirectory
import com.ai.assistance.quro.agent.runtime.CollabFeed
import com.ai.assistance.quro.agent.runtime.ManualTaskLauncher
import com.ai.assistance.quro.debug.HeadlessChatRunner
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// Starts the child session for a manual dispatch. Lives in ui because it
// creates the child ChatViewModel and applies the helper write gate.
object ManualTaskChildStarter {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val occupiedChildren = ConcurrentHashMap.newKeySet<String>()

    suspend fun start(context: Context, taskId: String): Result<Unit> = runCatching {
        val plan = withContext(Dispatchers.IO) { ManualTaskLauncher.loadPlan(context, taskId) }
        withContext(Dispatchers.Main) { startOnMain(context.applicationContext, plan) }
    }.onFailure {
        withContext(Dispatchers.IO) {
            ManualTaskLauncher.markFailed(context, taskId, it.message ?: "manual task failed to start")
        }
    }

    fun resumePending(context: Context) {
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) {
            AgentDirectory.awaitColdStartReconcile()
            for (taskId in ManualTaskLauncher.pendingIds(app)) {
                start(app, taskId)
            }
        }
    }

    private suspend fun startOnMain(context: Context, plan: ManualTaskLauncher.Plan) {
        if (!occupiedChildren.add(plan.childSessionId)) {
            error("子会话正在执行任务，不能重复派发。")
        }
        var started = false
        var registered = false
        val registry = AgentJobRegistry
        try {
            val otherBusy = withContext(Dispatchers.IO) {
                CollabFeed.dao(context).activeTasks().any { task ->
                    task.runSessionId == plan.childSessionId && task.id != plan.taskId
                }
            }
            if (otherBusy) error("子会话正在执行任务，不能重复派发。")

            registry.register(
                title = plan.title,
                label = "手动派发",
                origin = AgentJobOrigin.MANUAL,
                trigger = AgentJobTrigger.Immediate,
                target = AgentJobTarget.ChildOfCurrent(plan.parentSessionId, plan.taskId),
                prompt = plan.prompt,
                then = AgentJobThen.None,
                runSessionId = plan.childSessionId,
                id = plan.taskId,
            )
            registered = true
            val childVm = HeadlessChatRunner.viewModelFor(
                context,
                plan.childSessionId,
                ChatViewModelStore.PoolKind.CHILD,
            )
            if (childIsBusy(childVm)) error("子会话正在执行任务，不能重复派发。")
            val previousConfig = childVm.helperConfig
            childVm.helperConfig = HelperConfig(
                parentSessionId = plan.parentSessionId,
                parentToolUseId = plan.taskId,
                jobId = plan.taskId,
                maxTurns = HelperRunner.MAX_TURNS,
                title = plan.title,
                tierUsed = HelperModelTier.PRIMARY,
                allowedWritePaths = plan.writePaths,
                grantedTools = null,
                depth = 1,
            )
            val ready = withTimeoutOrNull(5_000L) { childVm.activeEntryId.first { it != null } }
            if (ready == null) {
                childVm.helperConfig = previousConfig
                error("child session could not resolve a provider")
            }
            if (childIsBusy(childVm)) {
                childVm.helperConfig = previousConfig
                error("子会话正在执行任务，不能重复派发。")
            }
            val queuedBefore = childVm.promptQueue.value.map { it.id }.toSet()
            val outcome = childVm.submitPrompt(plan.prompt)
            if (outcome !is ChatViewModel.SubmitOutcome.Sent) {
                childVm.helperConfig = previousConfig
                childVm.promptQueue.value
                    .filter { it.id !in queuedBefore }
                    .forEach { childVm.removeQueuedPrompt(it.id) }
                error("child session did not start ($outcome)")
            }
            registry.markRunning(plan.taskId, plan.childSessionId) {
                if (childVm.isStreaming.value) childVm.cancelStream()
            }
            started = true
            scope.launch {
                try {
                    childVm.isStreaming.first { it }
                    childVm.isStreaming.first { !it }
                    val last = childVm.messages.value.lastOrNull { it.role == "assistant" }
                    val state = if (last?.error != null) AgentJobState.FAILED else AgentJobState.DONE
                    registry.finish(plan.taskId, state, last?.content)
                } finally {
                    occupiedChildren.remove(plan.childSessionId)
                }
            }
        } catch (failure: Throwable) {
            if (registered) registry.finish(plan.taskId, AgentJobState.FAILED, null)
            throw failure
        } finally {
            if (!started) occupiedChildren.remove(plan.childSessionId)
        }
    }

    private fun childIsBusy(childVm: ChatViewModel): Boolean =
        childVm.isStreaming.value || childVm.promptQueue.value.isNotEmpty()
}
