package com.ai.assistance.quro.agent

import com.ai.assistance.quro.ProductionSources
import com.ai.assistance.quro.agent.runtime.ManualTaskDispatch
import com.ai.assistance.quro.agent.runtime.TaskBoard
import com.ai.assistance.quro.data.db.ChatSessionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManualTaskDispatchTest {

    private fun session(
        id: String,
        parentSessionId: String? = null,
        title: String = id,
    ) = ChatSessionEntity(
        id = id,
        title = title,
        modelId = "m1",
        createdAt = 1L,
        updatedAt = 1L,
        parentSessionId = parentSessionId,
    )

    @Test
    fun existingChildReadOnlyDispatchSucceedsAndBuildsUnchainedTask() {
        val child = session("child-1", parentSessionId = "main-1", title = "核对角色")
        val res = ManualTaskDispatch.validate(
            request = ManualTaskDispatch.Request(
                sourceSessionId = "main-1",
                sourceWorkId = "work-a",
                goal = "核对第三章人物称呼",
                rawWritePaths = "",
                target = ManualTaskDispatch.TargetChoice.Existing(child.id),
                confirmedSingleTask = true,
            ),
            sourceIsGroupRoom = false,
            existingTargetSession = child,
            targetIsGroupRoom = false,
            targetWorkId = "work-a",
            activeRunningScopes = emptyList(),
        )
        assertTrue(res is ManualTaskDispatch.ValidationResult.Ok)
        val busy = ManualTaskDispatch.validate(
            request = ManualTaskDispatch.Request(
                sourceSessionId = "main-1",
                sourceWorkId = "work-a",
                goal = "再派一次只读核对",
                rawWritePaths = "",
                target = ManualTaskDispatch.TargetChoice.Existing(child.id),
                confirmedSingleTask = true,
            ),
            sourceIsGroupRoom = false,
            existingTargetSession = child,
            targetIsGroupRoom = false,
            targetWorkId = "work-a",
            activeRunningScopes = emptyList(),
            busyChildSessionIds = setOf(child.id),
        )
        assertEquals(
            ManualTaskDispatch.ErrorCode.TARGET_CHILD_BUSY,
            (busy as ManualTaskDispatch.ValidationResult.Error).code,
        )
        val validated = (res as ManualTaskDispatch.ValidationResult.Ok).validated
        assertTrue(validated.readOnly)
        assertTrue(validated.writePaths.isEmpty())

        val records = ManualTaskDispatch.buildRecords(
            validated = validated,
            runSessionId = child.id,
            taskId = "task-1",
            eventId = "evt-1",
            nowMillis = 1234L,
        )
        assertEquals("main-1", records.task.parentSessionId)
        assertEquals("child-1", records.task.runSessionId)
        assertEquals(ManualTaskDispatch.ORIGIN_MANUAL, records.task.origin)
        assertEquals(ManualTaskDispatch.THEN_NONE, records.task.thenKind)
        assertEquals("pending", records.task.state)
        assertNull(records.task.parentToolUseId)
        assertEquals(TaskBoard.EVENT_GRANT, records.grantEvent.type)
        assertTrue(records.grantEvent.payloadJson!!.contains("\"write_paths\":[]"))
        assertTrue(records.grantEvent.payloadJson!!.contains("\"manual\":true"))
    }

    @Test
    fun createNewChildWithNormalizedWritePathsSucceeds() {
        val res = ManualTaskDispatch.validate(
            request = ManualTaskDispatch.Request(
                sourceSessionId = "main-1",
                sourceWorkId = "work-a",
                goal = "整理大纲",
                rawWritePaths = "./outline/, chapters\\draft",
                target = ManualTaskDispatch.TargetChoice.CreateNew("大纲子会话"),
            ),
            sourceIsGroupRoom = false,
            existingTargetSession = null,
            targetIsGroupRoom = false,
            targetWorkId = null,
            activeRunningScopes = emptyList(),
        )
        assertTrue(res is ManualTaskDispatch.ValidationResult.Ok)
        val validated = (res as ManualTaskDispatch.ValidationResult.Ok).validated
        assertFalse(validated.readOnly)
        assertEquals(listOf("outline", "chapters/draft"), validated.writePaths)

        val records = ManualTaskDispatch.buildRecords(validated, runSessionId = "child-new")
        assertTrue(records.grantEvent.payloadJson!!.contains("\"outline\",\"chapters/draft\""))
    }

    @Test
    fun rejectsBlankGoalAndMultiTaskBatch() {
        val blank = ManualTaskDispatch.validate(
            request = ManualTaskDispatch.Request(
                sourceSessionId = "main-1",
                goal = "   ",
                target = ManualTaskDispatch.TargetChoice.CreateNew(),
            ),
            sourceIsGroupRoom = false,
            existingTargetSession = null,
            targetIsGroupRoom = false,
            targetWorkId = null,
            activeRunningScopes = emptyList(),
        )
        assertEquals(
            ManualTaskDispatch.ErrorCode.BLANK_GOAL,
            (blank as ManualTaskDispatch.ValidationResult.Error).code,
        )

        val multi = ManualTaskDispatch.validate(
            request = ManualTaskDispatch.Request(
                sourceSessionId = "main-1",
                goal = "检查错字",
                target = ManualTaskDispatch.TargetChoice.CreateNew(),
                confirmedSingleTask = false,
            ),
            sourceIsGroupRoom = false,
            existingTargetSession = null,
            targetIsGroupRoom = false,
            targetWorkId = null,
            activeRunningScopes = emptyList(),
        )
        assertEquals(
            ManualTaskDispatch.ErrorCode.MULTI_TASK_NOT_ALLOWED,
            (multi as ManualTaskDispatch.ValidationResult.Error).code,
        )
    }

    @Test
    fun rejectsGroupRoomAndDraftSource() {
        val group = ManualTaskDispatch.validate(
            request = ManualTaskDispatch.Request(
                sourceSessionId = "group-1",
                goal = "测试",
                target = ManualTaskDispatch.TargetChoice.CreateNew(),
            ),
            sourceIsGroupRoom = true,
            existingTargetSession = null,
            targetIsGroupRoom = false,
            targetWorkId = null,
            activeRunningScopes = emptyList(),
        )
        assertEquals(
            ManualTaskDispatch.ErrorCode.GROUP_ROOM_FORBIDDEN,
            (group as ManualTaskDispatch.ValidationResult.Error).code,
        )

        val draft = ManualTaskDispatch.validate(
            request = ManualTaskDispatch.Request(
                sourceSessionId = "__new__123",
                goal = "测试",
                target = ManualTaskDispatch.TargetChoice.CreateNew(),
            ),
            sourceIsGroupRoom = false,
            existingTargetSession = null,
            targetIsGroupRoom = false,
            targetWorkId = null,
            activeRunningScopes = emptyList(),
        )
        assertEquals(
            ManualTaskDispatch.ErrorCode.DRAFT_SOURCE_SESSION,
            (draft as ManualTaskDispatch.ValidationResult.Error).code,
        )
    }

    @Test
    fun rejectsPathTraversalAndTooManyPaths() {
        val traversal = ManualTaskDispatch.validate(
            request = ManualTaskDispatch.Request(
                sourceSessionId = "main-1",
                goal = "写文件",
                rawWritePaths = "../secret",
                target = ManualTaskDispatch.TargetChoice.CreateNew(),
            ),
            sourceIsGroupRoom = false,
            existingTargetSession = null,
            targetIsGroupRoom = false,
            targetWorkId = null,
            activeRunningScopes = emptyList(),
        )
        assertEquals(
            ManualTaskDispatch.ErrorCode.INVALID_WRITE_PATH,
            (traversal as ManualTaskDispatch.ValidationResult.Error).code,
        )

        val abs = ManualTaskDispatch.validate(
            request = ManualTaskDispatch.Request(
                sourceSessionId = "main-1",
                goal = "写文件",
                rawWritePaths = "/etc/passwd",
                target = ManualTaskDispatch.TargetChoice.CreateNew(),
            ),
            sourceIsGroupRoom = false,
            existingTargetSession = null,
            targetIsGroupRoom = false,
            targetWorkId = null,
            activeRunningScopes = emptyList(),
        )
        assertEquals(
            ManualTaskDispatch.ErrorCode.INVALID_WRITE_PATH,
            (abs as ManualTaskDispatch.ValidationResult.Error).code,
        )

        val tooMany = ManualTaskDispatch.validate(
            request = ManualTaskDispatch.Request(
                sourceSessionId = "main-1",
                goal = "写文件",
                rawWritePaths = "a, b, c, d",
                target = ManualTaskDispatch.TargetChoice.CreateNew(),
            ),
            sourceIsGroupRoom = false,
            existingTargetSession = null,
            targetIsGroupRoom = false,
            targetWorkId = null,
            activeRunningScopes = emptyList(),
        )
        assertEquals(
            ManualTaskDispatch.ErrorCode.TOO_MANY_WRITE_PATHS,
            (tooMany as ManualTaskDispatch.ValidationResult.Error).code,
        )
    }

    @Test
    fun rejectsParallelOverlappingWriteScopeAndAllowsNonOverlapping() {
        val running = listOf(
            ManualTaskDispatch.ActiveWriteScope(
                taskId = "running-1",
                writePaths = listOf("chapters/01"),
                workId = "work-a",
            ),
        )
        val overlap = ManualTaskDispatch.validate(
            request = ManualTaskDispatch.Request(
                sourceSessionId = "main-1",
                sourceWorkId = "work-a",
                goal = "重写第一章",
                rawWritePaths = "chapters",
                target = ManualTaskDispatch.TargetChoice.CreateNew(),
            ),
            sourceIsGroupRoom = false,
            existingTargetSession = null,
            targetIsGroupRoom = false,
            targetWorkId = null,
            activeRunningScopes = running,
        )
        assertEquals(
            ManualTaskDispatch.ErrorCode.PARALLEL_DRAFT_OVERLAP,
            (overlap as ManualTaskDispatch.ValidationResult.Error).code,
        )

        val ok = ManualTaskDispatch.validate(
            request = ManualTaskDispatch.Request(
                sourceSessionId = "main-1",
                sourceWorkId = "work-a",
                goal = "写第二章",
                rawWritePaths = "chapters/02",
                target = ManualTaskDispatch.TargetChoice.CreateNew(),
            ),
            sourceIsGroupRoom = false,
            existingTargetSession = null,
            targetIsGroupRoom = false,
            targetWorkId = null,
            activeRunningScopes = running,
        )
        assertTrue(ok is ManualTaskDispatch.ValidationResult.Ok)
    }

    @Test
    fun enforcesCrossWorkAndForeignParentIsolation() {
        val crossWorkChild = session("child-b", parentSessionId = "main-1")
        val cross = ManualTaskDispatch.validate(
            request = ManualTaskDispatch.Request(
                sourceSessionId = "main-1",
                sourceWorkId = "work-a",
                goal = "测试隔离",
                target = ManualTaskDispatch.TargetChoice.Existing(crossWorkChild.id),
            ),
            sourceIsGroupRoom = false,
            existingTargetSession = crossWorkChild,
            targetIsGroupRoom = false,
            targetWorkId = "work-b",
            activeRunningScopes = emptyList(),
        )
        assertEquals(
            ManualTaskDispatch.ErrorCode.CROSS_WORK_TARGET,
            (cross as ManualTaskDispatch.ValidationResult.Error).code,
        )

        val foreignChild = session("child-x", parentSessionId = "main-other")
        val foreign = ManualTaskDispatch.validate(
            request = ManualTaskDispatch.Request(
                sourceSessionId = "main-1",
                sourceWorkId = "work-a",
                goal = "测试父子关系",
                target = ManualTaskDispatch.TargetChoice.Existing(foreignChild.id),
            ),
            sourceIsGroupRoom = false,
            existingTargetSession = foreignChild,
            targetIsGroupRoom = false,
            targetWorkId = "work-a",
            activeRunningScopes = emptyList(),
        )
        assertEquals(
            ManualTaskDispatch.ErrorCode.FOREIGN_PARENT_TARGET,
            (foreign as ManualTaskDispatch.ValidationResult.Error).code,
        )

        val groupTarget = session("child-g", parentSessionId = "main-1")
        val groupErr = ManualTaskDispatch.validate(
            request = ManualTaskDispatch.Request(
                sourceSessionId = "main-1",
                goal = "测试群聊目标",
                target = ManualTaskDispatch.TargetChoice.Existing(groupTarget.id),
            ),
            sourceIsGroupRoom = false,
            existingTargetSession = groupTarget,
            targetIsGroupRoom = true,
            targetWorkId = null,
            activeRunningScopes = emptyList(),
        )
        assertEquals(
            ManualTaskDispatch.ErrorCode.TARGET_IS_GROUP_ROOM,
            (groupErr as ManualTaskDispatch.ValidationResult.Error).code,
        )
    }

    @Test
    fun manualLaunchPlanKeepsReadOnlyAndGrantedWritePaths() {
        val readOnly = ManualTaskDispatch.buildRecords(
            validated = ManualTaskDispatch.Validated(
                sourceSessionId = "main-1",
                sourceWorkId = "work-a",
                goal = "只读核对称呼",
                writePaths = emptyList(),
                target = ManualTaskDispatch.TargetChoice.Existing("child-1"),
            ),
            runSessionId = "child-1",
            taskId = "task-read",
            eventId = "evt-read",
            nowMillis = 1L,
        )
        val readPlan = com.ai.assistance.quro.agent.runtime.ManualTaskLauncher.plan(
            readOnly.task,
            readOnly.grantEvent.payloadJson,
        )
        assertEquals("task-read", readPlan.taskId)
        assertEquals("child-1", readPlan.childSessionId)
        assertEquals("只读核对称呼", readPlan.prompt)
        assertTrue(readPlan.writePaths.isEmpty())

        val writable = ManualTaskDispatch.buildRecords(
            validated = ManualTaskDispatch.Validated(
                sourceSessionId = "main-1",
                sourceWorkId = "work-a",
                goal = "改第三章",
                writePaths = listOf("chapters/draft"),
                target = ManualTaskDispatch.TargetChoice.Existing("child-1"),
            ),
            runSessionId = "child-1",
            taskId = "task-write",
            eventId = "evt-write",
            nowMillis = 2L,
        )
        val writePlan = com.ai.assistance.quro.agent.runtime.ManualTaskLauncher.plan(
            writable.task,
            writable.grantEvent.payloadJson,
        )
        assertEquals(listOf("chapters/draft"), writePlan.writePaths)
    }

    @Test
    fun resumeWaitsUntilColdStartReconcileFinishes() {
        val starter = ProductionSources.read("ui/chat/ManualTaskChildStarter.kt")
        val awaitAt = starter.indexOf("AgentDirectory.awaitColdStartReconcile()")
        val pendingAt = starter.indexOf("ManualTaskLauncher.pendingIds")
        assertTrue(awaitAt >= 0)
        assertTrue(pendingAt > awaitAt)
        val occupyAt = starter.indexOf("ManualTaskChildOccupancy.tryAcquire")
        val readyAt = starter.indexOf("combine(vm.activeEntryId, vm.sessionLoadedState)")
        val prepareAt = starter.indexOf("vm.prepareManualTaskBeforeStart")
        val configAt = starter.indexOf("vm.helperConfig = HelperConfig")
        val submitAt = starter.indexOf("vm.submitManualTaskPrompt")
        val releaseAt = starter.indexOf("ManualTaskChildOccupancy.release")
        assertTrue(occupyAt >= 0 && readyAt > occupyAt && prepareAt > readyAt && configAt > prepareAt && submitAt > configAt)
        assertTrue(releaseAt > submitAt)
        assertTrue(starter.contains("removeQueuedPrompt"))
        assertTrue(starter.contains("SubmitOutcome.Sent"))
        val directory = ProductionSources.read("agent/runtime/AgentDirectory.kt")
        assertTrue(directory.contains("coldStartFinished.complete(Unit)"))
        assertTrue(directory.contains("suspend fun awaitColdStartReconcile"))
    }
}
