package com.ai.assistance.quro.speech.correction

/**
 * [T-layer-decouple] Conversation turn the voice corrector can read without
 * importing the chat bubble model.
 */
data class CorrectionTurn(
    val id: String,
    val role: String,
    val content: String,
    val blocks: List<CorrectionTurnBlock> = emptyList(),
)

data class CorrectionTurnBlock(
    val isText: Boolean,
    val content: String,
)
