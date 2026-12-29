package com.ai.assistance.quro.ui.chat

import android.content.Context
import com.ai.assistance.quro.data.model.LLMModel
import com.ai.assistance.quro.data.model.ModelEntry
import com.ai.assistance.quro.data.model.ProviderInstance
import com.ai.assistance.quro.data.model.RoutingStrategy
import com.ai.assistance.quro.data.repository.ChatRepository
import com.ai.assistance.quro.data.repository.ProviderRepository
import com.ai.assistance.quro.logging.AppLogger
import com.ai.assistance.quro.provider.LLMProvider
import com.ai.assistance.quro.provider.ProviderFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * [T-android-fallback-entry-identity] A fallback candidate carrying the entry id
 * it was built from (two instances may share a `model.id`).
 */
internal data class FallbackCandidate(
    val provider: LLMProvider,
    val entryId: String,
)

/**
 * Narrow host port connecting model/group selection, binding persistence, and
 * fallback chain resolution to [ChatViewModel].
 */
internal interface SessionModelRoutingHost {
    val context: Context
    val scope: CoroutineScope
    val providerRepository: ProviderRepository
    val chatRepository: ChatRepository
    val sessionId: String
    val realSessionId: String
    val activeSessionId: String

    var selectedGroupId: String?
    var selectedGroupName: String
    var activeEntryId: String?
    var currentModel: LLMModel?
    var currentProvider: LLMProvider?
    var modelName: String
    var providerName: String

    fun isEntryRecentlyFailed(entryId: String): Boolean
    fun noteEntryFailed(entryId: String?)
    fun clearEntryRecentlyFailed(entryId: String)
    fun incrementFallbackTrigger()
}

/**
 * Session model-group resolution, binding restoration, and fallback chain
 * builder extracted from [ChatViewModel]. Preserves exact routing strategy,
 * credential gating, user-switch protection, and persistence semantics.
 */
internal class SessionModelRouter(
    private val host: SessionModelRoutingHost,
) {
    companion object {
        private const val TAG_STREAM = "ChatVMStream"
    }

    data class EntryPick(
        val entry: ModelEntry,
        val instance: ProviderInstance,
        val apiKey: String,
    )

    fun restoreFromBinding(bindingJson: String?): Boolean {
        bindingJson ?: return false
        return try {
            val obj = JSONObject(bindingJson)
            when (obj.optString("type")) {
                "group" -> {
                    val groupId = obj.optString("groupId").takeIf { it.isNotEmpty() } ?: return false
                    val lastEntryId = obj.optString("lastEntryId").takeIf { it.isNotEmpty() }
                    val resolved = resolveProviderFromGroup(groupId, lastEntryId)
                    if (resolved) host.selectedGroupId = groupId
                    resolved
                }
                "entry" -> {
                    val entryId = obj.optString("entryId").takeIf { it.isNotEmpty() } ?: return false
                    val entry = host.providerRepository.config.value.modelEntries.find { it.id == entryId } ?: return false
                    val instance = host.providerRepository.instance(entry.providerInstanceId) ?: return false
                    if (!host.providerRepository.hasAnyCredential(instance)) return false
                    val apiKey = host.providerRepository.usableApiKey(instance) ?: ""
                    host.currentModel = entry.model
                    host.modelName = entry.model.displayName
                    host.providerName = instance.label.ifEmpty { entry.model.provider }
                    host.selectedGroupId = null
                    host.selectedGroupName = ""
                    host.activeEntryId = entry.id
                    host.currentProvider = ProviderFactory.create(
                        instance,
                        apiKey,
                        entry.model,
                        host.context,
                        sessionId = host.activeSessionId,
                        overrides = entry.overrides,
                    )
                    true
                }
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }

    fun resolveProviderFromGroup(groupId: String, preferredEntryId: String? = null): Boolean {
        val group = host.providerRepository.group(groupId) ?: return false
        val available = host.providerRepository.availableMemberEntries(group)
        if (available.isEmpty()) return false

        val targetEntry = available.firstOrNull { it.id == preferredEntryId }
            ?: when (group.strategy) {
                RoutingStrategy.loadBalance ->
                    available[
                        Math.floorMod(
                            host.realSessionId.ifEmpty { host.sessionId }.hashCode(),
                            available.size,
                        ),
                    ]
                RoutingStrategy.fallback ->
                    available.firstOrNull { !host.isEntryRecentlyFailed(it.id) }
                        ?: available.first()
            }

        val instance = host.providerRepository.instance(targetEntry.providerInstanceId) ?: return false
        val apiKey = host.providerRepository.usableApiKey(instance) ?: ""

        host.currentModel = targetEntry.model
        host.modelName = targetEntry.model.displayName
        host.providerName = instance.label.ifEmpty { targetEntry.model.provider }
        host.selectedGroupName = group.name
        host.activeEntryId = targetEntry.id
        host.currentProvider = ProviderFactory.create(
            instance,
            apiKey,
            targetEntry.model,
            host.context,
            sessionId = host.activeSessionId,
            overrides = targetEntry.overrides,
        )
        return true
    }

    fun applyNewChatDefaultModel(): Boolean {
        val entry = host.providerRepository.lastUsedVisibleEntry()
            ?: host.providerRepository.newestProviderNewestTextEntry()
            ?: return false
        val instance = host.providerRepository.instance(entry.providerInstanceId) ?: return false
        host.currentModel = entry.model
        host.modelName = entry.model.displayName
        host.activeEntryId = entry.id
        host.providerName = instance.label.ifEmpty { entry.model.provider }
        if (host.providerRepository.hasAnyCredential(instance)) {
            val apiKey = host.providerRepository.usableApiKey(instance) ?: ""
            host.currentProvider = ProviderFactory.create(
                instance,
                apiKey,
                entry.model,
                host.context,
                sessionId = host.activeSessionId,
                overrides = entry.overrides,
            )
        }
        return true
    }

    fun applyGroupSelection(groupId: String, entryId: String? = null): Boolean {
        host.selectedGroupId = groupId
        host.selectedGroupName = host.providerRepository.group(groupId)?.name ?: ""
        val resolved = resolveProviderFromGroup(groupId, entryId)
        if (resolved) {
            val bindingJson = if (entryId != null) {
                """{"type":"group","groupId":"$groupId","lastEntryId":"$entryId"}"""
            } else {
                """{"type":"group","groupId":"$groupId"}"""
            }
            persistBinding(bindingJson)
            if (entryId != null) {
                host.activeEntryId?.let { host.providerRepository.lastUsedEntryId = it }
            }
        }
        return resolved
    }

    fun prepareEntryPick(entryId: String): EntryPick? {
        val config = host.providerRepository.config.value
        val entry = config.modelEntries.find { it.id == entryId } ?: return null
        val instance = host.providerRepository.instance(entry.providerInstanceId) ?: return null
        if (!host.providerRepository.hasAnyCredential(instance)) return null
        val apiKey = host.providerRepository.usableApiKey(instance) ?: ""
        return EntryPick(entry = entry, instance = instance, apiKey = apiKey)
    }

    fun commitEntryPick(pick: EntryPick) {
        val (entry, instance, apiKey) = pick
        host.currentModel = entry.model
        host.clearEntryRecentlyFailed(entry.id)
        host.modelName = entry.model.displayName
        host.providerName = instance.label.ifEmpty { entry.model.provider }
        host.selectedGroupId = null
        host.selectedGroupName = ""
        host.activeEntryId = entry.id
        host.currentProvider = ProviderFactory.create(
            instance,
            apiKey,
            entry.model,
            host.context,
            sessionId = host.activeSessionId,
            overrides = entry.overrides,
        )
        persistBinding("""{"type":"entry","entryId":"${entry.id}"}""")
        host.providerRepository.lastUsedEntryId = entry.id
    }

    fun persistBinding(bindingJson: String) {
        val sid = host.realSessionId.takeIf { it.isNotEmpty() } ?: return
        val modelId = host.currentModel?.id ?: return
        host.scope.launch {
            host.chatRepository.updateSessionBinding(sid, bindingJson, modelId)
        }
    }

    fun findModelEntry(modelId: String): ModelEntry? =
        host.providerRepository.allVisibleEntries().find { it.model.id == modelId }

    fun adoptLoopFallbackBinding(
        nextCandidate: FallbackCandidate,
        classProviderAtSend: LLMProvider?,
        isRealModelChange: Boolean,
    ): Boolean {
        val next = nextCandidate.provider
        val userSwitchedMidTurn = !ChatViewModel.fallbackMayRebindSession(host.currentProvider, classProviderAtSend)
        if (userSwitchedMidTurn) {
            AppLogger.info(
                TAG_STREAM,
                "[SwitchModel] fallback to ${next.model.displayName} stays turn-local — " +
                    "user switched model mid-turn, binding kept",
            )
        } else {
            host.currentProvider = next
            host.modelName = next.model.displayName
            val newEntry = host.providerRepository.config.value.modelEntries.find {
                it.id == nextCandidate.entryId
            }
            if (newEntry != null) {
                host.activeEntryId = newEntry.id
                host.currentModel = newEntry.model
                val newInstance = host.providerRepository.instance(newEntry.providerInstanceId)
                if (newInstance != null) {
                    host.providerName = newInstance.label.ifEmpty { newEntry.model.provider }
                }
            }
            if (isRealModelChange) host.incrementFallbackTrigger()
            val groupId = host.selectedGroupId
            if (groupId != null && newEntry != null) {
                persistBinding("""{"type":"group","groupId":"$groupId","lastEntryId":"${newEntry.id}"}""")
            } else if (newEntry != null) {
                persistBinding("""{"type":"entry","entryId":"${newEntry.id}"}""")
            }
        }
        return !userSwitchedMidTurn
    }

    fun buildFallbackProviders(primaryProvider: LLMProvider): List<FallbackCandidate> {
        val groupId = host.selectedGroupId
            ?: return directEntryFallbackCandidates(primaryProvider)
        val config = host.providerRepository.config.value
        val group = config.modelGroups.find { it.id == groupId } ?: return emptyList()
        val members = group.memberEntryIds
        val activeEntry = host.activeEntryId
        val currentIdx = members.indexOfFirst { it == activeEntry }.takeIf { it >= 0 }
            ?: members.indexOfFirst { entryId ->
                config.modelEntries.find { it.id == entryId }?.model?.id == primaryProvider.model.id
            }
        val result = mutableListOf<FallbackCandidate>()
        for (offset in 1 until members.size) {
            val idx = if (currentIdx >= 0) (currentIdx + offset) % members.size else offset
            val entryId = members[idx]
            val entry = config.modelEntries.find { it.id == entryId } ?: continue
            val instance = config.instances.find { it.id == entry.providerInstanceId } ?: continue
            if (!instance.isEnabled) continue
            if (!host.providerRepository.hasAnyCredential(instance)) continue
            val apiKey = host.providerRepository.usableApiKey(instance) ?: ""
            val p = try {
                ProviderFactory.create(
                    instance,
                    apiKey,
                    entry.model,
                    host.context,
                    sessionId = host.activeSessionId,
                    overrides = entry.overrides,
                )
            } catch (_: Exception) {
                continue
            }
            result.add(FallbackCandidate(provider = p, entryId = entry.id))
        }
        return result
    }

    fun providerIdentity(entryId: String?): ProviderAvailability.Identity? {
        if (entryId == null) return null
        val config = host.providerRepository.config.value
        val entry = config.modelEntries.find { it.id == entryId } ?: return null
        val instance = config.instances.find { it.id == entry.providerInstanceId }
        return ProviderAvailability.Identity(
            entryId = entry.id,
            instanceId = entry.providerInstanceId,
            instanceLabel = instance?.label?.ifEmpty { null } ?: entry.model.provider,
            modelName = entry.model.displayName,
        )
    }

    fun unavailableGroupMembers(): List<String> {
        val groupId = host.selectedGroupId ?: return emptyList()
        val config = host.providerRepository.config.value
        val group = config.modelGroups.find { it.id == groupId } ?: return emptyList()
        val result = mutableListOf<String>()
        for (entryId in group.memberEntryIds) {
            val entry = config.modelEntries.find { it.id == entryId } ?: continue
            val instance = config.instances.find { it.id == entry.providerInstanceId } ?: continue
            val label = instance.label.ifEmpty { entry.model.provider }
            val reason = when {
                entry.isHidden -> "Hidden"
                !instance.isEnabled -> "Disabled"
                !host.providerRepository.hasAnyCredential(instance) -> "Not logged in"
                else -> continue
            }
            result.add("⚠️ ${entry.model.displayName} ($label): $reason")
        }
        return result
    }

    private fun directEntryFallbackCandidates(
        primaryProvider: LLMProvider,
    ): List<FallbackCandidate> {
        val config = host.providerRepository.config.value
        val groupId = config.defaultPrimaryGroupId ?: return emptyList()
        val group = config.modelGroups.find { it.id == groupId } ?: return emptyList()
        val activeEntry = host.activeEntryId
        val out = mutableListOf<FallbackCandidate>()
        for (entryId in group.memberEntryIds) {
            if (entryId == activeEntry) continue
            val entry = config.modelEntries.find { it.id == entryId } ?: continue
            if (entry.isHidden) continue
            if (entry.model.id == primaryProvider.model.id &&
                entry.providerInstanceId ==
                config.modelEntries.find { it.id == activeEntry }?.providerInstanceId
            ) continue
            val instance = config.instances.find { it.id == entry.providerInstanceId } ?: continue
            if (!instance.isEnabled) continue
            if (!host.providerRepository.hasAnyCredential(instance)) continue
            val apiKey = host.providerRepository.usableApiKey(instance) ?: ""
            val p = try {
                ProviderFactory.create(
                    instance,
                    apiKey,
                    entry.model,
                    host.context,
                    sessionId = host.activeSessionId,
                    overrides = entry.overrides,
                )
            } catch (_: Exception) {
                continue
            }
            out.add(FallbackCandidate(provider = p, entryId = entry.id))
        }
        return out
    }

    fun adoptFallbackCandidate(candidate: FallbackCandidate) {
        host.noteEntryFailed(host.activeEntryId)
        host.clearEntryRecentlyFailed(candidate.entryId)
        host.currentProvider = candidate.provider
        host.modelName = candidate.provider.model.displayName
        val newEntry = host.providerRepository.config.value.modelEntries
            .find { it.id == candidate.entryId }
        if (newEntry != null) {
            host.activeEntryId = newEntry.id
            host.currentModel = newEntry.model
            host.providerRepository.instance(newEntry.providerInstanceId)?.let { inst ->
                host.providerName = inst.label.ifEmpty { newEntry.model.provider }
            }
            val gid = host.selectedGroupId
            if (gid != null) {
                persistBinding("""{"type":"group","groupId":"$gid","lastEntryId":"${newEntry.id}"}""")
            } else {
                persistBinding("""{"type":"entry","entryId":"${newEntry.id}"}""")
            }
        }
        host.incrementFallbackTrigger()
    }

    fun resolveNextFallbackProvider(): LLMProvider? {
        val groupId = host.selectedGroupId ?: return null
        val group = host.providerRepository.group(groupId) ?: return null
        val currentEntryId = host.activeEntryId ?: return null
        val currentIdx = group.memberEntryIds.indexOf(currentEntryId)
        if (currentIdx < 0) return null

        val config = host.providerRepository.config.value
        for (i in 1 until group.memberEntryIds.size) {
            val nextIdx = (currentIdx + i) % group.memberEntryIds.size
            val entryId = group.memberEntryIds[nextIdx]
            val entry = config.modelEntries.find { it.id == entryId } ?: continue
            val instance = host.providerRepository.instance(entry.providerInstanceId) ?: continue
            if (!instance.isEnabled) continue
            if (!host.providerRepository.hasAnyCredential(instance)) continue
            val apiKey = host.providerRepository.usableApiKey(instance) ?: ""

            host.currentModel = entry.model
            host.modelName = entry.model.displayName
            host.activeEntryId = entry.id
            val provider = ProviderFactory.create(
                instance,
                apiKey,
                entry.model,
                host.context,
                sessionId = host.activeSessionId,
                overrides = entry.overrides,
            )
            host.currentProvider = provider
            return provider
        }
        return null
    }
}
