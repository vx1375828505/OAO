package com.ai.assistance.quro.agent.jobs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LastToolSnapshotTest {

    @Test
    fun `reads the newest assistant tool_use and maps status words`() {
        val snap = HelperRunner.lastToolSnapshot(
            listOf(
                SubAgentBubble("user"),
                SubAgentBubble(
                    role = "assistant",
                    toolBlocks = listOf(
                        SubAgentToolBlock("tool_use", "SUCCESS", "file_read", "读章节", "ok"),
                        SubAgentToolBlock("tool_use", "TIMEOUT", "shell_execute", "列出目录", "slow"),
                    ),
                ),
            ),
        )!!
        assertEquals("shell_execute \"列出目录\"", snap.name)
        assertEquals("failed", snap.status)
        assertEquals("slow", snap.summary)
    }

    @Test
    fun `no tool block means no snapshot`() {
        assertNull(HelperRunner.lastToolSnapshot(listOf(SubAgentBubble("assistant"))))
    }
}
