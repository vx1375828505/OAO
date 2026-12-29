package com.ai.assistance.quro.ui.chat

import com.ai.assistance.quro.data.model.AgentContentPart
import com.ai.assistance.quro.data.model.LLMMessage
import com.ai.assistance.quro.data.repository.ChatRepository
import com.ai.assistance.quro.tools.ToolExecutionResult

/**
 * [T-ctx-builder] How a tool's execution result enters the conversation, moved
 * from the agent loop and persistToolResultMessage: the ToolResult part (the
 * image rides as imageData, exactly as returned), the USER message appended to
 * history, and the row written for it. The writer is a parameter (production:
 * ChatRepository.appendMessage) so a test can persist into memory and rebuild.
 */
internal object ToolResultWrap {
    fun part(id: String, name: String, content: String, result: ToolExecutionResult): AgentContentPart.ToolResult =
        AgentContentPart.ToolResult(
                            id = id,
                            name = name,
                            content = content,
                            isError = !result.success,
                            imageData = result.imageData,
                            imageMimeType = result.imageMimeType,
                            imageLinuxPath = result.imageLinuxPath,
                        )

    fun historyMessage(resultParts: List<AgentContentPart>, dbMessageId: String?): LLMMessage =
            LLMMessage(
                role = LLMMessage.Role.USER,
                content = "",
                contentParts = resultParts,
                dbMessageId = dbMessageId,
            )

    /**
     * Persist tool results as a user-role message (mirrors iOS behavior).
     * [durationsMs] by tool_use id: written as iOS's `snapshot.duration`
     * (seconds) so the pill and fold times survive a reload. Returns the row id.
     */
    suspend fun persist(
        parts: List<AgentContentPart>,
        durationsMs: Map<String, Long>,
        sessionId: () -> String,
        append: suspend (sessionId: String, role: String, partsJson: String) -> String,
    ): String? {
        val results = parts.filterIsInstance<AgentContentPart.ToolResult>()
        if (results.isEmpty()) return null
        val partsJson = ChatPartsJson.toolResultPartsJson(results, durationsMs)
        return append(sessionId(), "user", partsJson)
    }
}
