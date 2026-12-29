package com.ai.assistance.quro.service

import com.ai.assistance.quro.R

/**
 * [T-layer-decouple] View-layer tool labels, icons and accent colours.
 *
 * Notifications and the floating overlay used to import these from the chat
 * Compose package. Chat UI still calls the same helpers through thin wrappers.
 */
object ToolPresentation {
    @androidx.annotation.DrawableRes
    fun iconRes(toolName: String?): Int = when (toolName) {
        "shell_execute" -> R.drawable.ic_tool_terminal
        "file_read" -> R.drawable.ic_tool_description
        "file_write" -> R.drawable.ic_tool_note_add
        "file_edit" -> R.drawable.ic_tool_edit_note
        "browser_use" -> R.drawable.ic_tool_globe
        "read_image" -> R.drawable.ic_tool_image
        "memory_write", "memory_get" -> R.drawable.ic_tool_psychology
        "web_search" -> R.drawable.ic_tool_search
        "subagent_task", "delegate_task", "agent_status" -> R.drawable.ic_tool_groups
        else -> R.drawable.ic_tool_build
    }

    @androidx.annotation.ColorInt
    fun accentColorInt(toolName: String?): Int = when (toolName) {
        "shell_execute" -> 0xFF34C759.toInt()
        "file_read" -> 0xFF32ADE6.toInt()
        "file_write" -> 0xFF007AFF.toInt()
        "file_edit" -> 0xFFFF9500.toInt()
        "browser_use" -> 0xFF007AFF.toInt()
        "read_image" -> 0xFFAF52DE.toInt()
        "memory_write", "memory_get" -> 0xFFFF2D55.toInt()
        "web_search" -> 0xFF32ADE6.toInt()
        "subagent_task", "delegate_task", "agent_status" -> 0xFFAF52DE.toInt()
        else -> 0xFF8E8E93.toInt()
    }

    fun friendlyTitle(toolName: String?): String = when (toolName) {
        null, "" -> "OAO"
        "shell_execute" -> "Execute Shell"
        "file_read" -> "Read File"
        "file_write" -> "Write File"
        "file_edit" -> "Edit File"
        "browser_use" -> "Browse Web"
        "read_image" -> "Read Image"
        "memory_write" -> "Write Memory"
        "memory_get" -> "Read Memory"
        "web_search" -> "Search Web"
        else -> toolName
            .split('_')
            .filter { it.isNotEmpty() }
            .joinToString(" ") { it.replaceFirstChar { ch -> ch.uppercase() } }
    }

    /** Dark sheet header fill used by the overlay logo disc. */
    const val OVERLAY_LOGO_DISC_COLOR: Int = 0xFF2C2C2E.toInt()
}
