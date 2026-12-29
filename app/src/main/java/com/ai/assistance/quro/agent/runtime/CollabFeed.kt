package com.ai.assistance.quro.agent.runtime

import android.content.Context
import com.ai.assistance.quro.data.db.AppDatabase
import java.util.UUID
import org.json.JSONObject

/**
 * [T-layer-decouple] Collaboration feed read/write API.
 *
 * Novel task and collab screens used to open [AppDatabase] themselves. They
 * now ask this object, which owns the DAO calls and keeps the card mapping
 * in [TaskBoard] / [CollabLog].
 */
object CollabFeed {
    data class BoardSnapshot(
        val cards: List<TaskBoard.Card>,
        val carryOver: List<TaskBoard.Card>,
    )

    data class DetailSnapshot(
        val card: TaskBoard.Card?,
        val lines: List<CollabLog.Line>,
    )

    fun dao(context: Context): AgentRuntimeDao =
        AppDatabase.getInstance(context.applicationContext).agentRuntimeDao()

    suspend fun loadBoard(
        context: Context,
        startOfTodayMillis: Long,
    ): BoardSnapshot = loadBoard(dao(context), startOfTodayMillis)

    suspend fun loadBoard(
        dao: AgentRuntimeDao,
        startOfTodayMillis: Long,
    ): BoardSnapshot {
        val tasks = dao.recentTasks(TaskBoard.DEFAULT_LIMIT)
        val events = if (tasks.isEmpty()) {
            emptyList()
        } else {
            dao.eventsOfTypes(TaskBoard.CARD_EVENT_TYPES, tasks.map { it.id })
        }
        val cards = TaskBoard.latestPerTask(TaskBoard.cards(tasks, events))
        return BoardSnapshot(cards, TaskBoard.carryOver(cards, startOfTodayMillis))
    }

    suspend fun loadDetail(
        context: Context,
        taskId: String,
        loadMessages: suspend (String) -> List<CollabLog.Msg>,
    ): DetailSnapshot = loadDetail(dao(context), taskId, loadMessages)

    suspend fun loadDetail(
        dao: AgentRuntimeDao,
        taskId: String,
        loadMessages: suspend (String) -> List<CollabLog.Msg>,
    ): DetailSnapshot {
        val task = dao.task(taskId) ?: return DetailSnapshot(null, emptyList())
        val key = TaskBoard.delegationKey(task)
        val rows = (
            task.parentSessionId?.let { dao.tasksOfParent(it, 200) }.orEmpty()
                .filter { TaskBoard.delegationKey(it) == key } + task
            ).distinctBy { it.id }
        val events = dao.eventsOfTypes(TaskBoard.CARD_EVENT_TYPES, rows.map { it.id })
        val card = TaskBoard.latestPerTask(TaskBoard.cards(rows, events)).firstOrNull()
        val msgs = task.runSessionId?.let { loadMessages(it) }.orEmpty()
        return DetailSnapshot(card, CollabLog.exchange(msgs, events))
    }

    suspend fun carryOverCount(
        context: Context,
        startOfTodayMillis: Long,
    ): Int = carryOverCount(dao(context), startOfTodayMillis)

    suspend fun carryOverCount(
        dao: AgentRuntimeDao,
        startOfTodayMillis: Long,
    ): Int {
        val tasks = dao.recentTasks(TaskBoard.DEFAULT_LIMIT)
        return TaskBoard.carryOver(TaskBoard.cards(tasks, emptyList()), startOfTodayMillis).size
    }

    suspend fun insertUserNote(
        context: Context,
        card: TaskBoard.Card,
        text: String,
        nowMillis: Long = System.currentTimeMillis(),
    ) = insertUserNote(dao(context), card, text, nowMillis)

    suspend fun insertUserNote(
        dao: AgentRuntimeDao,
        card: TaskBoard.Card,
        text: String,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        dao.insertEvent(
            AgentEventEntity(
                id = UUID.randomUUID().toString(),
                taskId = card.taskId,
                correlationId = card.correlationId,
                type = TaskBoard.EVENT_USER_NOTE,
                payloadJson = JSONObject().put("text", text).toString(),
                createdAt = nowMillis,
            ),
        )
    }

    suspend fun findTaskForChild(
        context: Context,
        parentSessionId: String,
        runSessionId: String,
    ): AgentTaskEntity? = dao(context).tasksOfParent(parentSessionId, 200)
        .firstOrNull { it.runSessionId == runSessionId }

    suspend fun grantedToolsForResume(
        context: Context,
        parentSessionId: String,
        toolUseId: String,
    ): List<String>? {
        val d = dao(context)
        val rows = d.tasksOfParent(parentSessionId, 200).filter { it.parentToolUseId == toolUseId }
        if (rows.isEmpty()) return null
        val events = d.eventsOfTypes(
            listOf(TaskBoard.EVENT_GRANT, ToolGrantHub.EVENT_TOOL_GRANT),
            rows.map { it.id },
        )
        return TaskBoard.grantedToolsForResume(events)
    }
}
