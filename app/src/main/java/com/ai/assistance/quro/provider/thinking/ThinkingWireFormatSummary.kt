package com.ai.assistance.quro.provider.thinking

/**
 * [T-layer-decouple] Human-readable wire-format summary shared by settings
 * and the config registry. Config used to import this from the Compose editor.
 */
fun wireFormatSummary(fmt: ThinkingWireFormat?): String = when (fmt) {
    null -> "no opinion"
    is ThinkingWireFormat.OmitEverything -> "send nothing"
    is ThinkingWireFormat.ReasoningEffort -> "reasoning_effort" + (fmt.offValue?.let { " · off = $it" } ?: "")
    is ThinkingWireFormat.ReasoningEffortNested -> "reasoning.effort" + (fmt.offValue?.let { " · off = $it" } ?: "")
    is ThinkingWireFormat.DeepSeekSibling -> "thinking + reasoning_effort"
    is ThinkingWireFormat.QwenDual -> "enable_thinking + budget"
    is ThinkingWireFormat.AnthropicThinking -> "anthropic thinking"
    is ThinkingWireFormat.GeminiBudget -> "thinkingBudget · floor ${fmt.floor}"
    is ThinkingWireFormat.GeminiThinkingLevel -> "thinkingLevel"
    is ThinkingWireFormat.BooleanToggle -> "boolean toggle · ${fmt.path}"
    is ThinkingWireFormat.ExtraBodyToggle -> "extra_body toggle · ${fmt.path}"
    is ThinkingWireFormat.CustomPath -> "custom path · ${fmt.path}"
}
