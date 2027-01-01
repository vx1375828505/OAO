package com.ai.assistance.quro.agent.runtime

import android.content.Context

// Reads a persisted manual task into the plan the child starter needs.
// Starting the child ViewModel stays in ui, so this package does not import chat UI.
object ManualTaskLauncher {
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

    suspend fun loadPlan(context: Context, taskId: String): Plan {
        val dao = CollabFeed.dao(context)
        val task = dao.task(taskId) ?: error("manual task $taskId is missing")
        if (task.origin != ManualTaskDispatch.ORIGIN_MANUAL) error("task $taskId is not a manual dispatch")
        if (task.state != "pending" && task.state != "running") error("manual task $taskId is ${task.state}")
        val grant = dao.eventsOfType(TaskBoard.EVENT_GRANT, listOf(task.id)).lastOrNull()?.payloadJson
        return plan(task, grant)
    }

    suspend fun pendingIds(context: Context): List<String> =
        CollabFeed.dao(context).pendingManualTasks().map { it.id }

    suspend fun childHasOtherActiveTask(context: Context, childSessionId: String, taskId: String): Boolean =
        ManualTaskChildOccupancy.activeTaskId(childSessionId)?.let { it != taskId } == true ||
            CollabFeed.dao(context).activeTasks().any { task ->
                task.runSessionId == childSessionId && task.id != taskId
            }

    suspend fun markFailed(context: Context, taskId: String, reason: String) {
        CollabFeed.dao(context).closeInterruptedTask(
            taskId,
            "failed",
            reason,
            System.currentTimeMillis(),
        )
    }

    suspend fun markCancelled(context: Context, taskId: String, reason: String) {
        CollabFeed.dao(context).closeInterruptedTask(
            taskId,
            "cancelled",
            reason,
            System.currentTimeMillis(),
        )
    }
}
