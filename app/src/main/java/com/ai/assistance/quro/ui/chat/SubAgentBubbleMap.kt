package com.ai.assistance.quro.ui.chat

import com.ai.assistance.quro.agent.jobs.SubAgentBubble
import com.ai.assistance.quro.agent.jobs.SubAgentToolBlock

/** [T-layer-decouple] Chat bubbles become helper-runner snapshots at the UI boundary. */
internal fun List<ChatMessage>.toSubAgentBubbles(): List<SubAgentBubble> = map { msg ->
    SubAgentBubble(
        role = msg.role,
        toolBlocks = msg.toolBlocks.map { block ->
            SubAgentToolBlock(
                kind = block.kind,
                toolStatus = block.toolStatus?.name,
                toolName = block.toolName,
                toolTitle = block.toolTitle,
                content = block.content,
            )
        },
    )
}
