package com.ai.assistance.quro.ui.chat

import com.ai.assistance.quro.data.db.MessageEntity

// Host-side copy of the Room row fields the chat mapper reads. The mapper
// itself only sees [ChatStoredMessage], so a unit test can build rows without
// constructing a persistence entity.
internal fun MessageEntity.toChatStoredMessage(): ChatStoredMessage = ChatStoredMessage(
    id = id,
    role = role,
    partsJson = partsJson,
    createdAt = createdAt,
    tokenUsage = tokenUsage,
    reasoningContent = reasoningContent,
    errorInfo = errorInfo,
)
