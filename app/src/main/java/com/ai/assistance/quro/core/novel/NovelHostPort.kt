package com.ai.assistance.quro.core.novel

/**
 * [T-layer-decouple] Explicit host capability port for `core/novel`.
 *
 * `core/novel` owns novel domain models, files, room engine, handoff pack, and
 * graph generation, while host capabilities (sessions, providers/models, skills,
 * headless turn execution, live VM model sync) live outside and are bound once at
 * startup in `MinisApp.onCreate()`.
 *
 * This lets `core/novel` stay free of `MinisApp`, `debug.HeadlessChatRunner`,
 * `ui.chat.ChatViewModel`, and Room DAOs, and makes every caller unit-testable
 * with a fake port.
 */
data class NovelModelOption(
    val entryId: String,
    val name: String,
    val provider: String,
)

data class NovelSessionSnapshot(
    val id: String,
    val title: String?,
    val modelId: String?,
    val memoryEnabled: Boolean,
)

data class NovelTurnTextRow(
    val role: String,
    val text: String?,
    val modelDisplayName: String? = null,
)

enum class NovelTurnStatus {
    COMPLETED,
    RUNNING,
    QUEUED,
    REJECTED,
    TIMEOUT,
    ERROR;

    val wire: String get() = name.lowercase()
}

data class NovelTurnOutcome(
    val status: NovelTurnStatus,
    val text: String? = null,
    val timedOut: Boolean = false,
    val error: String? = null,
)

data class NovelPromptOutcome(
    val status: String,
    val responseText: String?,
    val timedOut: Boolean,
)

interface NovelHostPort {
    fun isSkillEnabledForSession(skillId: String, sessionId: String): Boolean

    fun setSkillSessionOverride(sessionId: String, skillId: String, enabled: Boolean)

    fun modelOptions(): List<NovelModelOption>

    fun visibleEntryIds(): List<String>

    fun defaultPrimaryGroupId(): String?

    fun defaultModelId(): String

    fun modelDisplayName(entryId: String): String?

    fun modelBaseId(entryId: String): String?

    suspend fun createSession(
        modelId: String,
        title: String? = null,
        memoryEnabled: Boolean = true,
        parentSessionId: String? = null,
    ): String

    suspend fun getSession(sessionId: String): NovelSessionSnapshot?

    suspend fun loadSessionTextRows(sessionId: String): List<NovelTurnTextRow>

    suspend fun updateSessionLastMessage(sessionId: String, preview: String?, updatedAt: Long)

    suspend fun applyModelOverride(
        sessionId: String,
        modelEntryId: String?,
        modelGroupId: String?,
    ): String?

    suspend fun runTurn(
        sessionId: String,
        prompt: String,
        timeoutMs: Long,
    ): NovelTurnOutcome

    suspend fun prompt(
        sessionId: String,
        text: String,
        wait: Boolean,
        timeoutMs: Long,
    ): NovelPromptOutcome

    /**
     * Synchronize the in-memory live chat session's selected model (when open)
     * without overwriting global `lastUsedEntryId`, or persist the binding when
     * no live session VM exists.
     */
    suspend fun syncMemberModel(
        sessionId: String,
        entryId: String?,
        groupId: String?,
    )
}

object NovelHostRuntime {
    @Volatile
    private var bound: NovelHostPort? = null

    fun bind(port: NovelHostPort) {
        bound = port
    }

    fun resetForTest() {
        bound = null
    }

    fun isBound(): Boolean = bound != null

    fun portOrNull(): NovelHostPort? = bound

    fun port(): NovelHostPort =
        bound ?: error("NovelHostRuntime is not bound")
}
