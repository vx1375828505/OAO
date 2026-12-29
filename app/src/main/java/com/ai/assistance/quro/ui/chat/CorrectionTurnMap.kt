package com.ai.assistance.quro.ui.chat

import com.ai.assistance.quro.speech.correction.CorrectionTurn
import com.ai.assistance.quro.speech.correction.CorrectionTurnBlock

/** [T-layer-decouple] Chat bubbles become correction turns at the UI boundary. */
internal fun ChatMessage.toCorrectionTurn(): CorrectionTurn = CorrectionTurn(
    id = id,
    role = role,
    content = content,
    blocks = toolBlocks.map { CorrectionTurnBlock(isText = it.isText, content = it.content) },
)

internal fun List<ChatMessage>.toCorrectionTurns(): List<CorrectionTurn> = map { it.toCorrectionTurn() }
