package com.ai.assistance.quro.agent.jobs

/**
 * [T-layer-decouple] Last-tool snapshot input. HelperRunner reads this instead
 * of the chat bubble model.
 */
data class SubAgentBubble(
    val role: String,
    val toolBlocks: List<SubAgentToolBlock> = emptyList(),
)

data class SubAgentToolBlock(
    val kind: String,
    val toolStatus: String?,
    val toolName: String,
    val toolTitle: String,
    val content: String,
)
