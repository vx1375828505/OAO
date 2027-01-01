package com.ai.assistance.quro.agent.runtime

import android.content.Context
import com.ai.assistance.quro.core.novel.NovelRepository
import com.ai.assistance.quro.data.db.ChatSessionEntity
import com.ai.assistance.quro.data.repository.ChatRepository
import java.util.UUID

/**
 * Manual single-task dispatch validation and persistence helper.
 *
 * Reuses the existing [AgentTaskEntity], [TaskBoard.EVENT_GRANT], and
 * [ChatSessionEntity] parent/child relation without modifying AI delegation,
 * draft-branch confirmation gates, or writing group rooms.
 */
object ManualTaskDispatch {

    const val ORIGIN_MANUAL = "manual"
    const val TRIGGER_IMMEDIATE = "immediate"
    const val TARGET_CHILD_OF_CURRENT = "child_of_current"
    const val THEN_NONE = "none"
    const val MAX_WRITE_PATHS = 3
    const val MAX_TITLE_CHARS = 80
    const val DRAFT_BOUNDARY_NOTICE =
        "每次确认仅派发 1 项任务；默认只读，写入仍须经过草稿分支与作者确认，不会自动派发下一项。"

    sealed class TargetChoice {
        data class Existing(val sessionId: String) : TargetChoice()
        data class CreateNew(val title: String? = null) : TargetChoice()
    }

    data class Request(
        val sourceSessionId: String,
        val sourceWorkId: String? = null,
        val goal: String,
        val rawWritePaths: String = "",
        val target: TargetChoice,
        val confirmedSingleTask: Boolean = true,
    )

    data class ActiveWriteScope(
        val taskId: String,
        val writePaths: List<String>,
        val workId: String? = null,
    )

    data class Validated(
        val sourceSessionId: String,
        val sourceWorkId: String?,
        val goal: String,
        val writePaths: List<String>,
        val target: TargetChoice,
    ) {
        val readOnly: Boolean get() = writePaths.isEmpty()
    }

    enum class ErrorCode {
        BLANK_SOURCE_SESSION,
        DRAFT_SOURCE_SESSION,
        GROUP_ROOM_FORBIDDEN,
        BLANK_GOAL,
        MULTI_TASK_NOT_ALLOWED,
        TOO_MANY_WRITE_PATHS,
        INVALID_WRITE_PATH,
        PARALLEL_DRAFT_OVERLAP,
        TARGET_CHILD_BUSY,
        TARGET_NOT_FOUND,
        TARGET_IS_SELF,
        TARGET_IS_GROUP_ROOM,
        FOREIGN_PARENT_TARGET,
        CROSS_WORK_TARGET,
    }

    sealed class ValidationResult {
        data class Ok(val validated: Validated) : ValidationResult()
        data class Error(val code: ErrorCode, val message: String) : ValidationResult()
    }

    data class DispatchRecords(
        val task: AgentTaskEntity,
        val grantEvent: AgentEventEntity,
    )

    data class DispatchOutcome(
        val taskId: String,
        val runSessionId: String,
        val createdNewChild: Boolean,
        val readOnly: Boolean,
    )

    fun parseWritePaths(raw: String): List<String> =
        raw.split(',', '，', ';', '；', '\n', '\r')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    /**
     * Normalizes a relative workspace path and rejects absolute paths,
     * drive prefixes, or `..` traversal segments.
     */
    fun normalizeRelativePath(raw: String): String? {
        val replaced = raw.trim().replace('\\', '/')
        if (replaced.isEmpty()) return null
        if (replaced.startsWith("/")) return null
        if (replaced.length >= 2 && replaced[0].isLetter() && replaced[1] == ':') return null
        val collapsed = replaced.replace(Regex("/+"), "/").trimEnd('/')
        if (collapsed.isEmpty()) return null
        val segments = collapsed.split('/')
        val clean = mutableListOf<String>()
        for (seg in segments) {
            when (seg) {
                "", "." -> continue
                ".." -> return null
                else -> clean += seg
            }
        }
        return if (clean.isEmpty()) null else clean.joinToString("/")
    }

    fun pathsOverlap(a: String, b: String): Boolean {
        val na = normalizeRelativePath(a) ?: return false
        val nb = normalizeRelativePath(b) ?: return false
        return na == nb || na.startsWith("$nb/") || nb.startsWith("$na/")
    }

    fun validate(
        request: Request,
        sourceIsGroupRoom: Boolean,
        existingTargetSession: ChatSessionEntity?,
        targetIsGroupRoom: Boolean,
        targetWorkId: String?,
        activeRunningScopes: List<ActiveWriteScope>,
        busyChildSessionIds: Set<String> = emptySet(),
    ): ValidationResult {
        val sourceId = request.sourceSessionId.trim()
        if (sourceId.isEmpty()) {
            return ValidationResult.Error(ErrorCode.BLANK_SOURCE_SESSION, "缺少来源对话，无法派发任务。")
        }
        if (sourceId.startsWith("__new__")) {
            return ValidationResult.Error(ErrorCode.DRAFT_SOURCE_SESSION, "请先保存当前对话后再手动派发任务。")
        }
        if (sourceIsGroupRoom) {
            return ValidationResult.Error(ErrorCode.GROUP_ROOM_FORBIDDEN, "写作群聊内不支持直接手动派发子会话任务。")
        }
        if (!request.confirmedSingleTask) {
            return ValidationResult.Error(ErrorCode.MULTI_TASK_NOT_ALLOWED, "每次确认仅允许派发 1 项任务。")
        }
        val goal = request.goal.trim()
        if (goal.isEmpty()) {
            return ValidationResult.Error(ErrorCode.BLANK_GOAL, "请填写任务目标。")
        }

        val rawPaths = parseWritePaths(request.rawWritePaths)
        if (rawPaths.size > MAX_WRITE_PATHS) {
            return ValidationResult.Error(
                ErrorCode.TOO_MANY_WRITE_PATHS,
                "最多只能指定 $MAX_WRITE_PATHS 个可写范围，或留空保持只读。",
            )
        }
        val normalizedPaths = mutableListOf<String>()
        for (p in rawPaths) {
            val norm = normalizeRelativePath(p)
                ?: return ValidationResult.Error(
                    ErrorCode.INVALID_WRITE_PATH,
                    "可写范围路径无效：$p（仅支持相对目录，不允许上级跳转或绝对路径）。",
                )
            if (norm !in normalizedPaths) normalizedPaths += norm
        }

        val normalizedTarget = when (val t = request.target) {
            is TargetChoice.CreateNew -> {
                TargetChoice.CreateNew(t.title?.trim()?.ifEmpty { null })
            }
            is TargetChoice.Existing -> {
                val targetId = t.sessionId.trim()
                if (targetId.isEmpty() || existingTargetSession == null) {
                    return ValidationResult.Error(ErrorCode.TARGET_NOT_FOUND, "所选目标子会话不存在。")
                }
                if (targetId == sourceId) {
                    return ValidationResult.Error(ErrorCode.TARGET_IS_SELF, "不能把任务派发给当前主对话本身。")
                }
                if (targetIsGroupRoom) {
                    return ValidationResult.Error(ErrorCode.TARGET_IS_GROUP_ROOM, "不能把任务派发给写作群聊。")
                }
                if (existingTargetSession.parentSessionId != sourceId) {
                    return ValidationResult.Error(
                        ErrorCode.FOREIGN_PARENT_TARGET,
                        "所选子会话不属于当前主对话，请重新选择或新建。",
                    )
                }
                val srcWork = request.sourceWorkId?.trim()?.ifEmpty { null }
                val dstWork = targetWorkId?.trim()?.ifEmpty { null }
                if (srcWork != null && dstWork != null && srcWork != dstWork) {
                    return ValidationResult.Error(
                        ErrorCode.CROSS_WORK_TARGET,
                        "所选子会话绑定了其他作品，已阻止跨作品派发。",
                    )
                }
                if (srcWork == null && dstWork != null) {
                    return ValidationResult.Error(
                        ErrorCode.CROSS_WORK_TARGET,
                        "目标子会话已绑定作品，当前对话未绑定同一作品，已阻止派发。",
                    )
                }
                TargetChoice.Existing(targetId)
            }
        }

        val existingTargetId = (request.target as? TargetChoice.Existing)?.sessionId?.trim().orEmpty()
        if (existingTargetId.isNotEmpty() && existingTargetId in busyChildSessionIds) {
            return ValidationResult.Error(
                ErrorCode.TARGET_CHILD_BUSY,
                "所选子会话正在执行任务，请等它结束后再派发。",
            )
        }

        if (normalizedPaths.isNotEmpty()) {
            val srcWork = request.sourceWorkId?.trim()?.ifEmpty { null }
            for (scope in activeRunningScopes) {
                val sameOrSharedWork =
                    srcWork == null || scope.workId == null || srcWork == scope.workId
                if (!sameOrSharedWork) continue
                for (existingPath in scope.writePaths) {
                    for (candidate in normalizedPaths) {
                        if (pathsOverlap(existingPath, candidate)) {
                            return ValidationResult.Error(
                                ErrorCode.PARALLEL_DRAFT_OVERLAP,
                                "可写范围「$candidate」与运行中任务重合，请改用只读或等待原任务完成。",
                            )
                        }
                    }
                }
            }
        }

        return ValidationResult.Ok(
            Validated(
                sourceSessionId = sourceId,
                sourceWorkId = request.sourceWorkId?.trim()?.ifEmpty { null },
                goal = goal,
                writePaths = normalizedPaths,
                target = normalizedTarget,
            ),
        )
    }

    internal fun buildGrantJson(writePaths: List<String>): String {
        val pathsJson = writePaths.joinToString(separator = ",", prefix = "[", postfix = "]") { quoteJson(it) }
        return "{\"claim\":[],\"write_paths\":$pathsJson,\"tools\":[],\"acceptance\":[],\"manual\":true}"
    }

    private fun quoteJson(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (ch.code < 0x20) {
                    sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    fun buildRecords(
        validated: Validated,
        runSessionId: String,
        taskId: String = UUID.randomUUID().toString(),
        eventId: String = UUID.randomUUID().toString(),
        nowMillis: Long = System.currentTimeMillis(),
    ): DispatchRecords {
        val title = validated.goal
            .replace(Regex("\\s+"), " ")
            .trim()
            .let { if (it.length <= MAX_TITLE_CHARS) it else it.take(MAX_TITLE_CHARS - 1) + "…" }

        val task = AgentTaskEntity(
            id = taskId,
            correlationId = taskId,
            parentSessionId = validated.sourceSessionId,
            runSessionId = runSessionId,
            parentToolUseId = null,
            title = title,
            label = "手动派发",
            origin = ORIGIN_MANUAL,
            triggerKind = TRIGGER_IMMEDIATE,
            triggerJson = "{}",
            targetKind = TARGET_CHILD_OF_CURRENT,
            targetSessionId = runSessionId,
            targetMessageId = null,
            agentName = null,
            prompt = validated.goal,
            thenKind = THEN_NONE,
            thenTemplate = null,
            state = "pending",
            priority = 0,
            attempts = 0,
            maxAttempts = 1,
            deadlineAt = null,
            firedCount = 0,
            remaining = 1,
            progressLevel = "none",
            modelOrigin = null,
            tierUsed = null,
            summaryLine = null,
            wasResumed = 0,
            resultText = null,
            lastError = null,
            createdAt = nowMillis,
            updatedAt = nowMillis,
            startedAt = null,
            finishedAt = null,
        )

        val grantEvent = AgentEventEntity(
            id = eventId,
            taskId = taskId,
            correlationId = taskId,
            type = TaskBoard.EVENT_GRANT,
            payloadJson = buildGrantJson(validated.writePaths),
            createdAt = nowMillis,
        )

        return DispatchRecords(task = task, grantEvent = grantEvent)
    }

    /**
     * Validates against live Room + novel work bindings and persists exactly
     * one manual task and its `task.grant` event. Creates a new child session
     * only when [Request.target] is [TargetChoice.CreateNew].
     */
    suspend fun dispatch(
        context: Context,
        chatRepository: ChatRepository,
        isGroupRoomAnchor: (String) -> Boolean,
        request: Request,
    ): Result<DispatchOutcome> {
        val dao = CollabFeed.dao(context)
        val novelRepo = NovelRepository.fromContext(context)
        val sourceSession = chatRepository.getSession(request.sourceSessionId)
            ?: return Result.failure(IllegalArgumentException("未找到当前主对话。"))
        val sourceWorkId = request.sourceWorkId
            ?: novelRepo.findWorkBySession(sourceSession.id)?.id

        val existingTarget = when (val t = request.target) {
            is TargetChoice.Existing -> chatRepository.getSession(t.sessionId)
            is TargetChoice.CreateNew -> null
        }
        val targetWorkId = existingTarget?.let { target ->
            novelRepo.findWorkBySession(target.id)?.id
        }
        val targetIsGroupRoom = existingTarget != null && isGroupRoomAnchor(existingTarget.id)

        val activeTasks = dao.activeTasks()
        val grantEvents = if (activeTasks.isEmpty()) {
            emptyList()
        } else {
            dao.eventsOfType(TaskBoard.EVENT_GRANT, activeTasks.map { it.id })
        }
        val cards = TaskBoard.cards(activeTasks, grantEvents)
        val activeScopes = cards
            .filter { it.writePaths.isNotEmpty() }
            .map { card ->
                val workId = card.parentSessionId?.let { pid ->
                    novelRepo.findWorkBySession(pid)?.id
                }
                ActiveWriteScope(
                    taskId = card.taskId,
                    writePaths = card.writePaths,
                    workId = workId,
                )
            }
        val busyChildSessionIds = activeTasks.mapNotNull { it.runSessionId?.trim()?.ifEmpty { null } }.toSet()

        val validation = validate(
            request = request.copy(sourceWorkId = sourceWorkId),
            sourceIsGroupRoom = isGroupRoomAnchor(sourceSession.id),
            existingTargetSession = existingTarget,
            targetIsGroupRoom = targetIsGroupRoom,
            targetWorkId = targetWorkId,
            activeRunningScopes = activeScopes,
            busyChildSessionIds = busyChildSessionIds,
        )
        if (validation is ValidationResult.Error) {
            return Result.failure(IllegalArgumentException(validation.message))
        }
        val validated = (validation as ValidationResult.Ok).validated

        val createdNewChild: Boolean
        val runSessionId: String
        when (val target = validated.target) {
            is TargetChoice.Existing -> {
                createdNewChild = false
                runSessionId = target.sessionId
            }
            is TargetChoice.CreateNew -> {
                val fallbackTitle = validated.goal.replace(Regex("\\s+"), " ").trim().take(24)
                    .ifEmpty { "新子会话" }
                val newSession = chatRepository.createSession(
                    modelId = sourceSession.modelId,
                    title = target.title ?: fallbackTitle,
                    memoryEnabled = sourceSession.memoryEnabled != 0,
                    parentSessionId = sourceSession.id,
                    parentToolUseId = null,
                )
                createdNewChild = true
                runSessionId = newSession.id
            }
        }

        val records = buildRecords(validated = validated, runSessionId = runSessionId)
        dao.upsertTask(records.task)
        dao.insertEvent(records.grantEvent)

        return Result.success(
            DispatchOutcome(
                taskId = records.task.id,
                runSessionId = runSessionId,
                createdNewChild = createdNewChild,
                readOnly = validated.readOnly,
            ),
        )
    }
}
