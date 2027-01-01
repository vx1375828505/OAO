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
import com.ai.assistance.quro.agent.runtime.ManualTaskChildOccupancy
import com.ai.assistance.quro.agent.runtime.ManualTaskLauncher
import com.ai.assistance.quro.debug.HeadlessChatRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// Starts the child session for a manual dispatch. Lives in ui because it
// acquires the child ChatViewModel and applies the helper write gate.
object ManualTaskChildStarter {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal var childVmResolverForTest: ((Context, String) -> ChatViewModel)? = null

    suspend fun start(context: Context, taskId: String): Result<Unit> = runCatching {
        val plan = withContext(Dispatchers.IO) { ManualTaskLauncher.loadPlan(context, taskId) }
        val app = context.applicationContext
        withContext(Dispatchers.Main.immediate) {
            startPlanOnMain(
                plan = plan,
                hasOtherActiveTask = {
                    withContext(Dispatchers.IO) {
                        ManualTaskLauncher.childHasOtherActiveTask(app, plan.childSessionId, plan.taskId)
                    }
                },
                resolveChildVm = {
                    childVmResolverForTest?.invoke(app, plan.childSessionId)
                        ?: HeadlessChatRunner.viewModelFor(app, plan.childSessionId, ChatViewModelStore.PoolKind.CHILD)
                },
            )
        }
    }.onFailure { failure ->
        val cancelled = failure is CancellationException ||
            AgentJobRegistry.job(taskId)?.state == AgentJobState.CANCELLED
        withContext(Dispatchers.IO) {
            if (cancelled) {
                ManualTaskLauncher.markCancelled(
                    context,
                    taskId,
                    failure.message ?: "manual task cancelled",
                )
            } else {
                ManualTaskLauncher.markFailed(
                    context,
                    taskId,
                    failure.message ?: "manual task failed to start",
                )
            }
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

    internal suspend fun startPlanOnMain(
        plan: ManualTaskLauncher.Plan,
        hasOtherActiveTask: suspend () -> Boolean,
        resolveChildVm: () -> ChatViewModel,
        providerReadyTimeoutMs: Long = 5_000L,
    ) {
        if (!ManualTaskChildOccupancy.tryAcquire(plan.childSessionId, plan.taskId)) {
            error("子会话正在执行任务，不能重复派发。")
        }
        var started = false
        var registered = false
        var helperConfigAssigned = false
        var previousConfig: HelperConfig? = null
        val childVmRef = java.util.concurrent.atomic.AtomicReference<ChatViewModel?>(null)
        val registry = AgentJobRegistry

        try {
            coroutineScope {
                val startupJob = coroutineContext[Job]
                if (hasOtherActiveTask()) {
                    error("子会话正在执行任务，不能重复派发。")
                }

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
                registry.registerCancelHook(plan.taskId) {
                    startupJob?.cancel(CancellationException("manual task cancelled"))
                    childVmRef.get()?.let { vm ->
                        scope.launch(Dispatchers.Main.immediate) {
                            if (vm.isCompacting.value) vm.cancelCompact()
                            if (vm.isStreaming.value) vm.cancelStream()
                        }
                    }
                }

                val vm = resolveChildVm()
                childVmRef.set(vm)
                if (childIsBusy(vm)) {
                    error("子会话正在执行任务，不能重复派发。")
                }

                // Resolve provider readiness and initial history load BEFORE applying helperConfig so normal messages
                // cannot borrow manual-task permissions, and context measurement sees loaded DB history.
                val ready = withContext(Dispatchers.Default) {
                    withTimeoutOrNull(providerReadyTimeoutMs) {
                        combine(vm.activeEntryId, vm.sessionLoadedState) { entryId, loaded ->
                            entryId != null && loaded
                        }.first { it }
                    }
                }
                ensureActive()
                if (registry.job(plan.taskId)?.state == AgentJobState.CANCELLED) {
                    throw CancellationException("manual task cancelled during startup")
                }
                if (ready == null) {
                    error("child session could not resolve a provider")
                }
                if (childIsBusy(vm)) {
                    error("子会话正在执行任务，不能重复派发。")
                }

                // Pre-send auto-compaction is awaited explicitly before setting helperConfig or submitting
                // so a failed or cancelled compaction never leaves an orphaned delayed send behind.
                when (vm.prepareManualTaskBeforeStart(plan.taskId)) {
                    ChatViewModel.ManualTaskPrepareOutcome.READY -> Unit
                    ChatViewModel.ManualTaskPrepareOutcome.BUSY ->
                        error("子会话正在执行任务，不能重复派发。")
                    ChatViewModel.ManualTaskPrepareOutcome.COMPACT_FAILED ->
                        error("manual task pre-send compaction failed")
                }

                ensureActive()
                if (registry.job(plan.taskId)?.state == AgentJobState.CANCELLED) {
                    throw CancellationException("manual task cancelled before launch")
                }
                if (childIsBusy(vm)) {
                    error("子会话正在执行任务，不能重复派发。")
                }

                // Atomic launch on Main: snapshot -> set helperConfig -> submit -> hook watcher.
                previousConfig = vm.helperConfig?.takeIf { it.jobId != plan.taskId }
                val messageCountBefore = vm.messages.value.size
                val queuedBefore = vm.promptQueue.value.map { it.id }.toSet()
                vm.helperConfig = HelperConfig(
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
                helperConfigAssigned = true

                val outcome = vm.submitManualTaskPrompt(plan.taskId, plan.prompt)
                if (outcome !is ChatViewModel.SubmitOutcome.Sent) {
                    vm.helperConfig = previousConfig
                    helperConfigAssigned = false
                    vm.promptQueue.value
                        .filter { it.id !in queuedBefore }
                        .forEach { vm.removeQueuedPrompt(it.id) }
                    error("child session did not start ($outcome)")
                }

                val turnGen = vm.currentTurnGeneration()
                val turnJob = vm.currentTurnJob
                registry.markRunning(plan.taskId, plan.childSessionId) {
                    scope.launch(Dispatchers.Main.immediate) {
                        if (vm.isCompacting.value) vm.cancelCompact()
                        if (vm.isStreaming.value || turnJob?.isActive == true) vm.cancelStream()
                    }
                }
                if (registry.job(plan.taskId)?.state == AgentJobState.CANCELLED) {
                    if (vm.isCompacting.value) vm.cancelCompact()
                    if (vm.isStreaming.value || turnJob?.isActive == true) vm.cancelStream()
                }

                started = true
                scope.launch(Dispatchers.Main.immediate) {
                    try {
                        turnJob?.join()
                        if (vm.isStreaming.value) {
                            vm.isStreaming.first { !it }
                        }
                        val cancelled = registry.job(plan.taskId)?.state == AgentJobState.CANCELLED ||
                            vm.wasTurnGenerationCancelled(turnGen)
                        val turnAssistant = vm.messages.value
                            .drop(messageCountBefore)
                            .lastOrNull { it.role == "assistant" }
                        val failed = !cancelled && (
                            turnAssistant == null ||
                                turnAssistant.error != null ||
                                vm.error.value != null
                            )
                        val state = when {
                            cancelled -> AgentJobState.CANCELLED
                            failed -> AgentJobState.FAILED
                            else -> AgentJobState.DONE
                        }
                        val errorDetail = if (state == AgentJobState.FAILED) {
                            turnAssistant?.error ?: vm.error.value ?: "manual task ended without assistant response"
                        } else null
                        if (state == AgentJobState.FAILED) {
                            println(
                                "[T-STALL-DIAG] manualTask FAILED task=${plan.taskId.take(8)} " +
                                    "sid=${plan.childSessionId.take(8)} hasAssistant=${turnAssistant != null} reason=$errorDetail",
                            )
                        }
                        withContext(NonCancellable) {
                            vm.helperConfig = previousConfig
                            registry.finish(
                                plan.taskId,
                                state,
                                when (state) {
                                    AgentJobState.CANCELLED -> null
                                    AgentJobState.FAILED -> turnAssistant?.content?.takeIf { it.isNotBlank() } ?: errorDetail
                                    else -> turnAssistant?.content
                                },
                            )
                        }
                    } catch (failure: Throwable) {
                        withContext(NonCancellable) {
                            vm.helperConfig = previousConfig
                            val cancelled = failure is CancellationException ||
                                registry.job(plan.taskId)?.state == AgentJobState.CANCELLED ||
                                vm.wasTurnGenerationCancelled(turnGen)
                            if (!cancelled) {
                                println(
                                    "[T-STALL-DIAG] manualTask THROWABLE task=${plan.taskId.take(8)} " +
                                        "sid=${plan.childSessionId.take(8)} ${failure.javaClass.simpleName}: ${failure.message}",
                                )
                            }
                            registry.finish(
                                plan.taskId,
                                if (cancelled) AgentJobState.CANCELLED else AgentJobState.FAILED,
                                if (cancelled) null else failure.message,
                            )
                        }
                    } finally {
                        ManualTaskChildOccupancy.release(plan.childSessionId, plan.taskId)
                    }
                }
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                if (helperConfigAssigned) {
                    childVmRef.get()?.helperConfig = previousConfig
                }
                if (registered) {
                    val state = if (
                        failure is CancellationException ||
                        registry.job(plan.taskId)?.state == AgentJobState.CANCELLED
                    ) {
                        AgentJobState.CANCELLED
                    } else {
                        AgentJobState.FAILED
                    }
                    registry.finish(plan.taskId, state, null)
                }
            }
            throw failure
        } finally {
            if (!started) {
                ManualTaskChildOccupancy.release(plan.childSessionId, plan.taskId)
            }
        }
    }

    private fun childIsBusy(childVm: ChatViewModel): Boolean =
        childVm.isManualTaskBusyOnSession()
}
