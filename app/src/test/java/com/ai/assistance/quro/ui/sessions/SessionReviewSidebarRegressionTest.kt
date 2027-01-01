package com.ai.assistance.quro.ui.sessions

import com.ai.assistance.quro.agent.userask.PendingAsk
import com.ai.assistance.quro.agent.userask.UserAskQuestion
import com.ai.assistance.quro.agent.userask.UserAskQuestionType
import com.ai.assistance.quro.agent.userask.UserAskState
import com.ai.assistance.quro.data.db.ChatSessionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionReviewSidebarRegressionTest {

    private fun session(
        id: String,
        parentId: String? = null,
        folderId: String? = null,
    ) = ChatSessionEntity(
        id = id,
        title = id,
        modelId = "m1",
        createdAt = 1L,
        updatedAt = 1L,
        folderId = folderId,
        parentSessionId = parentId,
    )

    private fun ask(
        requestId: String,
        sessionId: String,
        toolCallId: String,
        type: UserAskQuestionType,
        createdAtMs: Long,
        state: UserAskState = UserAskState.PENDING,
    ) = PendingAsk(
        requestId = requestId,
        sessionId = sessionId,
        toolCallId = toolCallId,
        questions = listOf(UserAskQuestion(type = type, question = "q-$requestId")),
        answers = emptyList(),
        state = state,
        createdAtMs = createdAtMs,
        expiresAtMs = null,
        timeoutMinutes = 0,
    )

    @Test
    fun folderParentShowsTreeRowsOutsideSearchEvenWithoutMarkers() {
        val child = session("child-a", parentId = "parent-a", folderId = "folder-1")
        val index = mapOf("parent-a" to listOf(child))
        assertTrue(
            SessionReviewMarkers.shouldShowTreeRows(
                parentId = "parent-a",
                index = index,
                markers = emptyMap(),
                isSearching = false,
                inFolder = true,
            ),
        )
    }

    @Test
    fun searchShowsTreeRowsOnlyWhenDescendantHasPendingReviewOrDecide() {
        val childPending = session("child-pending", parentId = "parent-a", folderId = "folder-1")
        val childClean = session("child-clean", parentId = "parent-b", folderId = "folder-1")
        val index = mapOf(
            "parent-a" to listOf(childPending),
            "parent-b" to listOf(childClean),
        )
        val markers = SessionReviewMarkers.derive(
            listOf(
                ask("req-1", "child-pending", "tc-1", UserAskQuestionType.CONFIRM, 100L),
            ),
        )
        assertTrue(
            SessionReviewMarkers.shouldShowTreeRows(
                parentId = "parent-a",
                index = index,
                markers = markers,
                isSearching = true,
                inFolder = true,
            ),
        )
        assertFalse(
            SessionReviewMarkers.shouldShowTreeRows(
                parentId = "parent-b",
                index = index,
                markers = markers,
                isSearching = true,
                inFolder = true,
            ),
        )
    }

    @Test
    fun preservesReviewDecideDistinctionTargetJumpAndSingleItemClear() {
        val child = session("child-a", parentId = "parent-a", folderId = "folder-1")
        val index = mapOf("parent-a" to listOf(child))
        val decideAsk = ask("req-decide", "child-a", "tc-decide", UserAskQuestionType.OPTIONS, 10L)
        val reviewAsk = ask("req-review", "child-a", "tc-review", UserAskQuestionType.CONFIRM, 20L)

        val initial = SessionReviewMarkers.derive(listOf(decideAsk, reviewAsk))
        val m = initial["child-a"]!!
        assertEquals(SessionReviewMarkers.Kind.REVIEW, m.kind)
        assertEquals(1, m.reviewCount)
        assertEquals(1, m.decideCount)
        assertEquals("req-review", m.primaryTarget?.requestId)
        assertEquals("tc-review", m.primaryTarget?.toolCallId)

        val summary = SessionReviewMarkers.summary("parent-a", index, initial)
        assertEquals(1, summary.review)
        assertEquals(1, summary.decide)

        val afterClearingReview = SessionReviewMarkers.derive(
            listOf(decideAsk, reviewAsk.copy(state = UserAskState.ANSWERED)),
        )
        val remaining = afterClearingReview["child-a"]!!
        assertEquals(SessionReviewMarkers.Kind.DECIDE, remaining.kind)
        assertEquals(0, remaining.reviewCount)
        assertEquals(1, remaining.decideCount)
        assertEquals("req-decide", remaining.primaryTarget?.requestId)
        assertEquals("tc-decide", remaining.primaryTarget?.toolCallId)
    }

    @Test
    fun enforcesCrossWorkParentIsolationDuringSearchAndInFolder() {
        val childWorkA = session("child-work-a", parentId = "parent-work-a", folderId = "folder-1")
        val childWorkB = session("child-work-b", parentId = "parent-work-b", folderId = "folder-1")
        val index = mapOf(
            "parent-work-a" to listOf(childWorkA),
            "parent-work-b" to listOf(childWorkB),
        )
        val markers = SessionReviewMarkers.derive(
            listOf(
                ask("req-b", "child-work-b", "tc-b", UserAskQuestionType.CONFIRM, 50L),
            ),
        )

        assertTrue(SessionReviewMarkers.summary("parent-work-a", index, markers).isEmpty)
        assertFalse(
            SessionReviewMarkers.shouldShowTreeRows(
                parentId = "parent-work-a",
                index = index,
                markers = markers,
                isSearching = true,
                inFolder = true,
            ),
        )
        assertEquals(1, SessionReviewMarkers.summary("parent-work-b", index, markers).review)
        assertTrue(
            SessionReviewMarkers.shouldShowTreeRows(
                parentId = "parent-work-b",
                index = index,
                markers = markers,
                isSearching = true,
                inFolder = true,
            ),
        )
    }
}
