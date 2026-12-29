package com.ai.assistance.quro.agent

import com.ai.assistance.quro.ProductionSources
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-layer-decouple] CollabFeed owns the DAO calls the novel screens used to make. */
class CollabFeedWiringTest {
    @Test
    fun `feed loads cards and writes notes through the runtime dao`() {
        val src = ProductionSources.read("agent/runtime/CollabFeed.kt")
        assertTrue(src.contains("dao.recentTasks(TaskBoard.DEFAULT_LIMIT)"))
        assertTrue(src.contains("dao.eventsOfTypes(TaskBoard.CARD_EVENT_TYPES"))
        assertTrue(src.contains("TaskBoard.delegationKey(task)"))
        assertTrue(src.contains("TaskBoard.EVENT_USER_NOTE"))
        assertTrue(src.contains("CollabLog.exchange"))
        assertFalse(src.contains("com.ai.assistance.quro.ui."))
    }
}
