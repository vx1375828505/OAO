package com.ai.assistance.quro.ui.novel

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.quro.agent.runtime.ManualTaskDispatch
import com.ai.assistance.quro.data.db.ChatSessionEntity
import com.ai.assistance.quro.data.repository.ChatRepository
import com.ai.assistance.quro.ui.chat.ManualTaskChildStarter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Confirmation dialog for manually dispatching exactly one task from the
 * current main conversation. Prefers existing child sessions and only creates
 * a new child session when the author explicitly selects that option.
 */
@Composable
fun ManualTaskDispatchSheet(
    sourceSessionId: String,
    existingChildren: List<ChatSessionEntity>,
    chatRepository: ChatRepository,
    isGroupRoomAnchor: (String) -> Boolean,
    onDismiss: () -> Unit,
    onDispatched: (ManualTaskDispatch.DispatchOutcome) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var goal by remember(sourceSessionId) { mutableStateOf("") }
    var writePathsRaw by remember(sourceSessionId) { mutableStateOf("") }
    // Prefer the most recently updated existing child session; only default to
    // creating a new child when there are none yet.
    val defaultExistingId = remember(existingChildren) {
        existingChildren.maxByOrNull { it.updatedAt }?.id
    }
    var selectedTargetId by remember(sourceSessionId, defaultExistingId) {
        mutableStateOf(defaultExistingId ?: NEW_CHILD_SENTINEL)
    }
    var newChildTitle by remember(sourceSessionId) { mutableStateOf("") }
    var errorText by remember(sourceSessionId) { mutableStateOf<String?>(null) }
    var submitting by remember { mutableStateOf(false) }

    val scheme = MaterialTheme.colorScheme

    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        title = {
            Text(
                text = "手动派一项任务",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = ManualTaskDispatch.DRAFT_BOUNDARY_NOTICE,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )

                OutlinedTextField(
                    value = goal,
                    onValueChange = {
                        goal = it
                        errorText = null
                    },
                    label = { Text("任务目标（必填）") },
                    placeholder = { Text("例如：核对第三章人物称呼是否前后一致") },
                    minLines = 2,
                    maxLines = 4,
                    enabled = !submitting,
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = writePathsRaw,
                    onValueChange = {
                        writePathsRaw = it
                        errorText = null
                    },
                    label = { Text("可写范围（留空 = 只读）") },
                    placeholder = { Text("最多 3 个相对目录，用逗号或换行分隔") },
                    minLines = 1,
                    maxLines = 3,
                    enabled = !submitting,
                    modifier = Modifier.fillMaxWidth(),
                )

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "目标子会话（优先复用已有）",
                        style = MaterialTheme.typography.labelLarge,
                        color = scheme.onSurface,
                    )

                    existingChildren.forEachIndexed { idx, child ->
                        val label = child.title?.trim().takeUnless { it.isNullOrEmpty() }
                            ?: "子会话 ${idx + 1}"
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !submitting) {
                                    selectedTargetId = child.id
                                    errorText = null
                                }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = selectedTargetId == child.id,
                                onClick = {
                                    selectedTargetId = child.id
                                    errorText = null
                                },
                                enabled = !submitting,
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = label,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !submitting) {
                                selectedTargetId = NEW_CHILD_SENTINEL
                                errorText = null
                            }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = selectedTargetId == NEW_CHILD_SENTINEL,
                            onClick = {
                                selectedTargetId = NEW_CHILD_SENTINEL
                                errorText = null
                            },
                            enabled = !submitting,
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = "新建子会话（显式确认）",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }

                    if (selectedTargetId == NEW_CHILD_SENTINEL) {
                        OutlinedTextField(
                            value = newChildTitle,
                            onValueChange = { newChildTitle = it },
                            label = { Text("新子会话名称（可选）") },
                            placeholder = { Text("留空则取任务目标前 24 字") },
                            singleLine = true,
                            enabled = !submitting,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp, top = 4.dp),
                        )
                    }
                }

                if (!errorText.isNullOrBlank()) {
                    Text(
                        text = errorText.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.error,
                    )
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !submitting,
            ) {
                Text("取消")
            }
        },
        confirmButton = {
            Button(
                enabled = !submitting,
                onClick = {
                    val target = if (selectedTargetId == NEW_CHILD_SENTINEL) {
                        ManualTaskDispatch.TargetChoice.CreateNew(newChildTitle)
                    } else {
                        ManualTaskDispatch.TargetChoice.Existing(selectedTargetId)
                    }
                    submitting = true
                    errorText = null
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            ManualTaskDispatch.dispatch(
                                context = context.applicationContext,
                                chatRepository = chatRepository,
                                isGroupRoomAnchor = isGroupRoomAnchor,
                                request = ManualTaskDispatch.Request(
                                    sourceSessionId = sourceSessionId,
                                    goal = goal,
                                    rawWritePaths = writePathsRaw,
                                    target = target,
                                    confirmedSingleTask = true,
                                ),
                            )
                        }
                        val started = result.getOrNull()?.let { outcome ->
                            ManualTaskChildStarter.start(
                                context.applicationContext,
                                outcome.taskId,
                            )
                        }
                        submitting = false
                        val outcome = result.getOrNull()
                        if (outcome != null && started?.isSuccess == true) {
                            onDispatched(outcome)
                        } else {
                            errorText = started?.exceptionOrNull()?.message
                                ?: result.exceptionOrNull()?.message
                                ?: "派发失败，请稍后重试。"
                        }
                    }
                },
            ) {
                Text(if (submitting) "派发中…" else "确认派发（1 项）")
            }
        },
    )
}

private const val NEW_CHILD_SENTINEL = "__create_new_child__"
