package com.ai.assistance.quro

import com.ai.assistance.quro.agent.runtime.TurnContext
import com.ai.assistance.quro.agent.runtime.TurnStatus
import com.ai.assistance.quro.core.novel.NovelHostPort
import com.ai.assistance.quro.core.novel.NovelModelOption
import com.ai.assistance.quro.core.novel.NovelPromptOutcome
import com.ai.assistance.quro.core.novel.NovelSessionSnapshot
import com.ai.assistance.quro.core.novel.NovelTurnOutcome
import com.ai.assistance.quro.core.novel.NovelTurnStatus
import com.ai.assistance.quro.core.novel.NovelTurnTextRow
import com.ai.assistance.quro.debug.HeadlessChatRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [T-layer-decouple] Live application adapter binding [NovelHostPort] to
 * repositories and [HeadlessChatRunner].
 *
 * Installed once in [MinisApp.onCreate] so `core/novel` stays completely free of
 * `MinisApp`, `debug.HeadlessChatRunner`, `ui.chat.ChatViewModel`, and Room DAOs.
 */
internal class AppNovelHostPort(
    private val app: MinisApp,
) : NovelHostPort {

    private fun chatRepo() =
        app.chatRepositoryOrNull ?: error("Application subsystems are not ready")

    private fun providerRepo() =
        app.providerRepositoryOrNull ?: error("Application subsystems are not ready")

    override fun isSkillEnabledForSession(skillId: String, sessionId: String): Boolean {
        if (!app.subsystemsReady()) return false
        return app.skillRepository.isEnabledForSession(skillId, sessionId)
    }

    override fun setSkillSessionOverride(sessionId: String, skillId: String, enabled: Boolean) {
        if (!app.subsystemsReady()) return
        app.skillRepository.setSessionOverride(sessionId, skillId, enabled)
    }

    override fun modelOptions(): List<NovelModelOption> {
        val repo = providerRepo()
        return repo.allVisibleEntries().map { e ->
            NovelModelOption(
                entryId = e.id,
                name = e.model.displayName,
                provider = repo.instance(e.providerInstanceId)?.label.orEmpty(),
            )
        }
    }

    override fun visibleEntryIds(): List<String> =
        providerRepo().allVisibleEntries().map { it.id }

    override fun defaultPrimaryGroupId(): String? {
        val cfg = providerRepo().config.value
        return cfg.defaultPrimaryGroupId?.takeIf { gid -> cfg.modelGroups.any { it.id == gid } }
    }

    override fun defaultModelId(): String =
        providerRepo().allVisibleEntries().firstOrNull()?.baseModel?.id
            ?: error("还没有可用的模型，先在设置里加一个")

    override fun modelDisplayName(entryId: String): String? =
        providerRepo().allVisibleEntries().firstOrNull { it.id == entryId }?.model?.displayName

    override fun modelBaseId(entryId: String): String? =
        providerRepo().allVisibleEntries().firstOrNull { it.id == entryId }?.baseModel?.id

    override suspend fun createSession(
        modelId: String,
        title: String?,
        memoryEnabled: Boolean,
        parentSessionId: String?,
    ): String {
        val created = chatRepo().createSession(
            modelId = modelId,
            title = title,
            memoryEnabled = memoryEnabled,
            parentSessionId = parentSessionId,
        )
        return created.id
    }

    override suspend fun getSession(sessionId: String): NovelSessionSnapshot? {
        val s = chatRepo().getSession(sessionId) ?: return null
        return NovelSessionSnapshot(
            id = s.id,
            title = s.title,
            modelId = s.modelId,
            memoryEnabled = s.memoryEnabled == 1,
        )
    }

    override suspend fun loadSessionTextRows(sessionId: String): List<NovelTurnTextRow> {
        val rows = chatRepo().loadMessages(sessionId)
        return rows.map { row ->
            NovelTurnTextRow(
                role = row.role,
                text = HeadlessChatRunner.extractText(row.partsJson),
                modelDisplayName = row.modelDisplayName,
            )
        }
    }

    override suspend fun updateSessionLastMessage(sessionId: String, preview: String?, updatedAt: Long) {
        val repo = app.chatRepositoryOrNull ?: return
        repo.updateLastMessage(sessionId, preview, updatedAt)
    }

    override suspend fun applyModelOverride(
        sessionId: String,
        modelEntryId: String?,
        modelGroupId: String?,
    ): String? = HeadlessChatRunner.applyModelOverride(app, sessionId, modelEntryId, modelGroupId)

    override suspend fun runTurn(
        sessionId: String,
        prompt: String,
        timeoutMs: Long,
    ): NovelTurnOutcome {
        val res = HeadlessChatRunner.runTurn(
            agentId = sessionId,
            prompt = prompt,
            ctx = TurnContext(context = app, sessionId = sessionId, timeoutMs = timeoutMs),
        )
        return NovelTurnOutcome(
            status = when (res.status) {
                TurnStatus.COMPLETED -> NovelTurnStatus.COMPLETED
                TurnStatus.RUNNING -> NovelTurnStatus.RUNNING
                TurnStatus.QUEUED -> NovelTurnStatus.QUEUED
                TurnStatus.REJECTED -> NovelTurnStatus.REJECTED
                TurnStatus.TIMEOUT -> NovelTurnStatus.TIMEOUT
                TurnStatus.ERROR -> NovelTurnStatus.ERROR
            },
            text = res.text,
            timedOut = res.timedOut,
            error = res.error,
        )
    }

    override suspend fun prompt(
        sessionId: String,
        text: String,
        wait: Boolean,
        timeoutMs: Long,
    ): NovelPromptOutcome {
        val res = HeadlessChatRunner.prompt(
            context = app,
            sessionId = sessionId,
            text = text,
            wait = wait,
            timeoutMs = timeoutMs,
        )
        return NovelPromptOutcome(
            status = res.status,
            responseText = res.responseText,
            timedOut = res.timedOut,
        )
    }

    override suspend fun syncMemberModel(
        sessionId: String,
        entryId: String?,
        groupId: String?,
    ) {
        val repo = providerRepo()
        val vm = HeadlessChatRunner.existingViewModel(sessionId)
        if (vm == null) {
            // 会话还没在内存里：写进它的绑定，下次打开/开跑时按绑定恢复。
            when {
                entryId != null -> HeadlessChatRunner.applyModelOverride(app, sessionId, entryId, null)
                groupId != null -> HeadlessChatRunner.applyModelOverride(app, sessionId, null, groupId)
            }
            return
        }
        if (vm.isStreaming.value) return
        withContext(Dispatchers.Main) {
            when {
                entryId != null -> {
                    if (vm.activeEntryId.value != entryId || vm.selectedGroupId.value != null) {
                        // selectEntry 会把它记成「上次用的模型」，新对话会默认用它；群聊里换模型不该影响那个。
                        val prev = repo.lastUsedEntryId
                        vm.selectEntry(entryId)
                        repo.lastUsedEntryId = prev
                    }
                }
                groupId != null -> {
                    if (vm.selectedGroupId.value != groupId) vm.selectGroup(groupId)
                }
            }
        }
    }
}
