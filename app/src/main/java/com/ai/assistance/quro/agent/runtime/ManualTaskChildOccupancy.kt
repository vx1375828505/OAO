package com.ai.assistance.quro.agent.runtime

import java.util.concurrent.ConcurrentHashMap

// Tracks exclusive ownership of a child session across manual-task startup
// (provider resolution and pre-send compaction), atomic launch, and active
// execution so normal chat sends, retries, and resumes cannot interleave or
// inherit manual-task HelperConfig grants.
object ManualTaskChildOccupancy {
    private val owners = ConcurrentHashMap<String, String>()

    fun tryAcquire(childSessionId: String, taskId: String): Boolean {
        if (childSessionId.isBlank() || taskId.isBlank()) return false
        return owners.putIfAbsent(childSessionId, taskId) == null
    }

    fun release(childSessionId: String, taskId: String): Boolean {
        if (childSessionId.isBlank() || taskId.isBlank()) return false
        return owners.remove(childSessionId, taskId)
    }

    fun isOccupied(childSessionId: String): Boolean =
        childSessionId.isNotEmpty() && owners.containsKey(childSessionId)

    fun activeTaskId(childSessionId: String): String? =
        if (childSessionId.isEmpty()) null else owners[childSessionId]

    fun isBlockedExternalSend(
        sessionId: String,
        manualTaskId: String?,
        allowUserAskForActiveTask: Boolean,
    ): Boolean {
        val owner = activeTaskId(sessionId) ?: return false
        if (manualTaskId != null && manualTaskId == owner) return false
        if (allowUserAskForActiveTask) return false
        return true
    }

    internal fun resetForTest() {
        owners.clear()
    }
}
