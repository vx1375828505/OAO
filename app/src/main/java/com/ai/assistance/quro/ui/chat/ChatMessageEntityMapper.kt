package com.ai.assistance.quro.ui.chat

import android.net.Uri
import android.util.Log
import com.ai.assistance.quro.agent.ToolTitleReminder
import com.ai.assistance.quro.agent.userask.UserAskPromptText
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

// Plain row the chat mapper reads. Persistence copies these fields at the
// host boundary; this type does not depend on Room.
internal data class ChatStoredMessage(
    val id: String,
    val role: String,
    val partsJson: String,
    val createdAt: Long,
    val tokenUsage: String? = null,
    val reasoningContent: String? = null,
    val errorInfo: String? = null,
)

// Pure mapper converting stored chat rows into UI [ChatMessage] models and
// decoding partial/complete tool-call JSON payloads for live streaming pills
// and loop-detector keys. Extracted from [ChatViewModel].
internal object ChatMessageEntityMapper {
    private const val TAG = "ChatViewModel"

    private data class ToolResultData(
        val output: String,
        val success: Boolean,
        val durationMs: Long = 0L,
    )

    private val systemReminderRegex =
        Regex("\\s*<system-reminder>.*?</system-reminder>\\s*", RegexOption.DOT_MATCHES_ALL)

    fun stripSystemReminders(text: String): String =
        if (!text.contains("<system-reminder>")) text
        else systemReminderRegex.replace(text, "")

    /**
     * [T-android-retry-attachment-loss] Remove the `<user-attached-files>` XML
     * inventory from a persisted text part for display/title fallback only.
     */
    fun stripAttachedFilesXml(text: String): String {
        val startIdx = text.indexOf("<user-attached-files>")
        if (startIdx < 0) return text
        val endTag = "</user-attached-files>"
        val endIdx = text.indexOf(endTag, startIdx)
        return if (endIdx >= 0) {
            text.substring(0, startIdx) + text.substring(endIdx + endTag.length)
        } else {
            text.substring(0, startIdx)
        }
    }

    // Convert a flat list of stored rows into UI [ChatMessage]s, merging
    // `toolResult` data from user-role messages back into their corresponding
    // [AssistantBlock]s and folding consecutive assistant turns into one bubble.
    fun toChatMessages(
        entities: List<ChatStoredMessage>,
        mediaBaseDir: File,
        cancelledMarker: String,
        legacyCancelledMarker: String,
    ): List<ChatMessage> {
        val toolResultMap = mutableMapOf<String, ToolResultData>()
        for (entity in entities) {
            if (entity.role != "user") continue
            try {
                val array = JSONArray(entity.partsJson)
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    if (obj.optString("type") == "toolResult") {
                        val value = obj.getJSONObject("value")
                        val toolUseId = value.optString("toolUseId", "")
                        if (toolUseId.isNotEmpty()) {
                            toolResultMap[toolUseId] = ToolResultData(
                                output = value.optString("output", ""),
                                success = value.optBoolean("success", true),
                                durationMs = ToolDurationWire.restoreMs(value),
                            )
                        }
                    }
                }
            } catch (_: Exception) { /* skip malformed */ }
        }

        return entities.mapNotNull { entity ->
            var text = ""
            val blocks = mutableListOf<AssistantBlock>()
            val restoredImageUris = mutableListOf<Uri>()
            val restoredImageNames = mutableListOf<String>()
            val restoredFileNames = mutableListOf<String>()
            val restoredAttachmentUris = mutableListOf<Uri>()

            if (entity.role == "assistant" && !entity.reasoningContent.isNullOrEmpty()) {
                blocks.add(
                    AssistantBlock(
                        id = "thinking_restored_${entity.id}",
                        kind = "thinking",
                        content = entity.reasoningContent,
                        toolTitle = "Thinking",
                        toolStatus = ToolBlockStatus.SUCCESS,
                    ),
                )
            }

            try {
                val array = JSONArray(entity.partsJson)
                var textBlockCounter = 0
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    when (obj.optString("type")) {
                        "text" -> {
                            val raw = obj.optString("value", "")
                            val t = stripAttachedFilesXml(stripSystemReminders(raw)).let {
                                if (it != raw) it.trim() else it
                            }
                            if (t.isEmpty()) continue
                            text += t
                            if (entity.role == "assistant") {
                                blocks.add(
                                    AssistantBlock(
                                        id = "text_restored_${entity.id}_${textBlockCounter++}",
                                        kind = "text",
                                        content = t,
                                    ),
                                )
                            }
                        }
                        "toolUse" -> {
                            val value = obj.getJSONObject("value")
                            val toolId = value.optString("toolUseId", "")
                            if (toolId.startsWith("thinking_")) continue
                            val toolInput = value.optString("input", "")
                            val result = toolResultMap[toolId]
                            val pageURL = value.optString("pageURL", "").ifEmpty { null }
                            val imgPath = value.optString("imageFilePath", "").ifEmpty { null }
                            blocks.add(
                                AssistantBlock(
                                    id = toolId,
                                    kind = "tool_use",
                                    toolName = value.optString("name", ""),
                                    toolTitle = value.optString("description", ""),
                                    toolArgs = toolInput,
                                    content = result?.output?.let { ToolTitleReminder.stripForDisplay(it) }
                                        ?.lines()?.takeLast(80)?.joinToString("\n") ?: "",
                                    toolStatus = when {
                                        result == null -> ToolBlockStatus.SUCCESS
                                        !result.success && (
                                            result.output.startsWith(cancelledMarker) ||
                                                result.output.startsWith(legacyCancelledMarker)
                                            ) -> ToolBlockStatus.CANCELLED
                                        result.success -> ToolBlockStatus.SUCCESS
                                        else -> ToolBlockStatus.FAILED
                                    },
                                    browserURL = pageURL,
                                    imageFilePath = imgPath,
                                    durationMs = result?.durationMs ?: 0L,
                                    thoughtSignature = value.optString("thoughtSignature", "").ifEmpty { null },
                                ),
                            )
                        }
                        "mediaRef" -> {
                            if (entity.role != "user") continue
                            val value = obj.optJSONObject("value") ?: continue
                            val rel = value.optString("relativePath", "")
                            if (rel.isEmpty()) continue
                            val file = File(mediaBaseDir, rel)
                            if (!file.exists()) continue
                            val mime = value.optString("mimeType", "")
                            val name = value.optString("originalFileName", "").ifEmpty { file.name }
                            if (mime.startsWith("image/")) {
                                restoredImageUris.add(Uri.fromFile(file))
                                restoredImageNames.add(name)
                            } else {
                                restoredAttachmentUris.add(Uri.fromFile(file))
                                restoredFileNames.add(name)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(
                    TAG,
                    "toChatMessages: failed to parse partsJson for id=${entity.id} " +
                        "len=${entity.partsJson.length} role=${entity.role}: ${e.javaClass.simpleName}: ${e.message}",
                )
                text = "(message could not be parsed: ${e.javaClass.simpleName}, " +
                    "${entity.partsJson.length} bytes)"
            }

            if (entity.role == "user" && text.isBlank() && restoredImageUris.isEmpty()) return@mapNotNull null
            if (entity.role == "assistant" && text.isBlank() && blocks.isEmpty() &&
                entity.errorInfo.isNullOrBlank()
            ) return@mapNotNull null
            ChatMessage(
                id = entity.id,
                role = entity.role,
                content = text,
                imageUris = restoredImageUris,
                attachmentNames = restoredImageNames + restoredFileNames,
                attachmentUris = restoredAttachmentUris,
                toolBlocks = blocks,
                sourceDbIds = listOf(entity.id),
                tokenUsage = if (entity.role == "assistant") {
                    ChatTokenUsage.parse(entity.tokenUsage)
                } else null,
                completedAt = if (entity.role == "assistant") entity.createdAt else null,
                error = entity.errorInfo?.takeIf { it.isNotBlank() },
            )
        }.let { messages ->
            val merged = mutableListOf<ChatMessage>()
            for (msg in messages) {
                val prev = merged.lastOrNull()
                if (msg.role == "assistant" && prev?.role == "assistant") {
                    val seen = mutableSetOf<String>()
                    val combinedBlocks = (prev.toolBlocks + msg.toolBlocks)
                        .asReversed()
                        .filter { seen.add(it.id) }
                        .asReversed()
                    val combinedText = when {
                        prev.content.isBlank() -> msg.content
                        msg.content.isBlank() -> prev.content
                        else -> prev.content + "\n\n" + msg.content
                    }
                    merged[merged.lastIndex] = prev.copy(
                        id = msg.id,
                        content = combinedText,
                        toolBlocks = combinedBlocks,
                        sourceDbIds = prev.sourceDbIds + msg.sourceDbIds,
                        error = msg.error ?: prev.error,
                        tokenUsage = msg.tokenUsage ?: prev.tokenUsage,
                        completedAt = msg.completedAt ?: prev.completedAt,
                    )
                } else {
                    merged.add(msg)
                }
            }
            merged
        }
    }

    /**
     * Extract a string value for [key] from partial (possibly truncated) JSON
     * while a tool call's arguments are still streaming in.
     */
    fun extractPartialStringValue(key: String, json: String): String? {
        val patterns = listOf("\"$key\": \"", "\"$key\":\"")
        for (p in patterns) {
            val at = json.indexOf(p)
            if (at < 0) continue
            val after = json.substring(at + p.length)
            return unescapePartialJsonString(findUnescapedEnd(after))
        }
        return null
    }

    private fun findUnescapedEnd(s: String): String {
        var i = 0
        val n = s.length
        while (i < n) {
            val c = s[i]
            if (c == '\\') {
                i += 2
                continue
            }
            if (c == '"') return s.substring(0, i)
            i++
        }
        return s
    }

    private fun unescapePartialJsonString(s: String): String =
        s.replace("\\n", "\n")
            .replace("\\t", "\t")
            .replace("\\\"", "\"")
            .replace("\\/", "/")
            .replace("\\\\", "\\")

    /**
     * Humanize a snake_case tool name into a Title-Case label for pill headers
     * while the model's own `tool_title` arg has not yet streamed in.
     */
    fun friendlyToolTitle(toolName: String): String = when (toolName) {
        "shell_execute" -> "Execute Shell"
        "file_read" -> "Read File"
        "file_write" -> "Write File"
        "file_edit" -> "Edit File"
        "browser_use" -> "Browse Web"
        "read_image" -> "Read Image"
        "memory_write" -> "Write Memory"
        "memory_get" -> "Read Memory"
        UserAskPromptText.TOOL_NAME -> "Question for you"
        "web_search" -> "Search Web"
        else -> toolName
            .split('_')
            .filter { it.isNotEmpty() }
            .joinToString(" ") { it.replaceFirstChar { ch -> ch.uppercase() } }
    }

    /**
     * Parse the JSON tool-arguments string into a plain Map for the loop
     * detector. Malformed JSON degrades gracefully to an empty map.
     */
    fun parseToolParams(argsJson: String): Map<String, Any?> {
        if (argsJson.isBlank()) return emptyMap()
        return try {
            val obj = JSONObject(argsJson)
            val out = HashMap<String, Any?>(obj.length())
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.get(k)
                out[k] = if (v == JSONObject.NULL) null else v
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }
}
