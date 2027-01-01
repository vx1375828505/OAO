package com.ai.assistance.quro.agent.runtime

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
import com.ai.assistance.quro.debug.HeadlessChatRunner
import com.ai.assistance.quro.ui.chat.ChatViewModel
import com.ai.assistance.quro.ui.chat.ChatViewModelStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// Starts a manually dispatched child. The task row is already persisted;
// this attaches the helper gate, sends the goal, and closes the same task
// when the child stops streaming.
object ManualTaskLauncher {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    data class Plan(
        val taskId: String,
        val parentSessionId: String,
        val childSessionId: String,
        val title: String,
        val prompt: String,
        val writePaths: List<String>,
    )

    fun plan(task: AgentTaskEntity, grantJson: String?): Plan {
        val parent = task.parentSessionId?.trim().orEmpty()
        val child = task.runSessionId?.trim().orEmpty()
        require(parent.isNotEmpty()) { "manual task ${task.id} has no parent session" }
        require(child.isNotEmpty()) { "manual task ${task.id} has no child session" }
        val prompt = task.prompt?.trim().orEmpty()
        require(prompt.isNotEmpty()) { "manual task ${task.id} has no goal" }
        val writePaths = grantJson?.let { TaskBoard.parseGrant(it)?.second }.orEmpty()
        return Plan(
            taskId = task.id,
            parentSessionId = parent,
            childSessionId = child,
            title = task.title,
            prompt = prompt,
            writePaths = writePaths,
        )
    }

    suspend fun start(context: Context, taskId: String): Result<Unit> = runCatching {
        val dao = CollabFeed.dao(context)
        val task = dao.task(taskId) ?: error("manual task $taskId is missing")
        if (task.origin != ManualTaskDispatch.ORIGIN_MANUAL) error("task $taskId is not a manual dispatch")
        if (task.state != "pending" && task.state != "running") error("manual task $taskId is ${task.state}")
        val grant = dao.eventsOfType(TaskBoard.EVENT_GRANT, listOf(task.id)).lastOrNull()?.payloadJson
        val plan = plan(task, grant)
        withContext(Dispatchers.Main) { startOnMain(context.applicationContext, plan) }
    }

    fun resumePending(context: Context) {
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) {
            val pending = CollabFeed.dao(app).pendingManualTasks()
            for (task in pending) {
                start(app, task.id).onFailure {
                    CollabFeed.dao(app).closeInterruptedTask(
                        task.id,
                        "failed",
                        it.message ?: "manual task failed to resume",
                        System.currentTimeMillis(),
                    )
                }
            }
        }
    }

    private suspend fun startOnMain(context: Context, plan: Plan) {
        val registry = AgentJobRegistry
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
        val childVm = HeadlessChatRunner.viewModelFor(
            context,
            plan.childSessionId,
            ChatViewModelStore.PoolKind.CHILD,
        )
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
            registry.finish(plan.taskId, AgentJobState.FAILED, null)
            error("child session could not resolve a provider")
        }
        val outcome = childVm.submitPrompt(plan.prompt)
        if (outcome !is ChatViewModel.SubmitOutcome.Sent) {
            registry.finish(plan.taskId, AgentJobState.FAILED, null)
            error("child session did not start ($outcome)")
        }
        registry.markRunning(plan.taskId, plan.childSessionId) {
            if (childVm.isStreaming.value) childVm.cancelStream()
        }
        scope.launch {
            childVm.isStreaming.first { it }
            childVm.isStreaming.first { !it }
            val last = childVm.messages.value.lastOrNull { it.role == "assistant" }
            val state = if (last?.error != null) AgentJobState.FAILED else AgentJobState.DONE
            registry.finish(plan.taskId, state, last?.content)
        }
    }
}
