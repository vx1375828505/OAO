package com.ai.assistance.quro.core.novel.room

import android.content.Context
import com.ai.assistance.quro.agent.runtime.TurnResult
import com.ai.assistance.quro.agent.runtime.TurnStatus
import com.ai.assistance.quro.core.novel.NovelHostPort
import com.ai.assistance.quro.core.novel.NovelHostRuntime
import com.ai.assistance.quro.core.novel.NovelTurnStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * [T-novel-room] 写作群聊在 App 里的入口：把引擎、调度接到真的会话上。
 *
 * - 一个房间 = 一个「锚点」会话（会话列表里叫「群聊 · 标题」）+ 每个成员一个子会话，
 *   子会话挂在锚点下面，侧边栏会话树里展开就能看到每个角色自己的对话。
 * - 点锚点会话打开的是群聊页，不是普通对话页（见 ChatSplitScaffoldRoute）。
 * - 成员回话走 [NovelHostPort.runTurn]，跟子代理、定时任务同一条发送路径，
 *   用的是成员会话自己的模型和工具。
 */
object RoomRuntime {

    private const val DEFAULT_TURN_TIMEOUT_MS = 5 * 60_000L

    @Volatile private var scheduler: RoomScheduler? = null
    @Volatile private var anchors: Map<String, String> = emptyMap()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun scheduler(context: Context): RoomScheduler {
        scheduler?.let { return it }
        synchronized(this) {
            scheduler?.let { return it }
            val app = context.applicationContext
            val engine = RoomEngine(RoomStore.fromContext(app))
            val s = RoomScheduler(
                engine = engine,
                scope = scope,
                runTurn = { sessionId, prompt ->
                    runCatching { syncModel(sessionId) }
                    val res = NovelHostRuntime.port().runTurn(sessionId, prompt, DEFAULT_TURN_TIMEOUT_MS)
                    TurnResult(
                        status = when (res.status) {
                            NovelTurnStatus.COMPLETED -> TurnStatus.COMPLETED
                            NovelTurnStatus.RUNNING -> TurnStatus.RUNNING
                            NovelTurnStatus.QUEUED -> TurnStatus.QUEUED
                            NovelTurnStatus.REJECTED -> TurnStatus.REJECTED
                            NovelTurnStatus.TIMEOUT -> TurnStatus.TIMEOUT
                            NovelTurnStatus.ERROR -> TurnStatus.ERROR
                        },
                        text = res.text,
                        timedOut = res.timedOut,
                        error = res.error,
                    )
                },
                onMessage = { room, preview ->
                    // 锚点会话在会话列表里显示最新一条，并排到前面。
                    val host = NovelHostRuntime.portOrNull()
                    if (host != null) {
                        scope.launch(Dispatchers.IO) {
                            runCatching { host.updateSessionLastMessage(room.anchorSessionId, preview, System.currentTimeMillis()) }
                        }
                    }
                },
            )
            anchors = engine.rooms().associate { it.anchorSessionId to it.id }
            scheduler = s
            return s
        }
    }

    /** 这个会话是不是某个群聊的锚点；是就返回房间 id。 */
    fun roomIdForSession(context: Context, sessionId: String?): String? {
        if (sessionId == null) return null
        scheduler(context)
        return anchors[sessionId]
    }

    /**
     * 建群：先建锚点会话，再给每个成员建一个挂在它下面的子会话。
     * 返回房间（打开它用 [Room.anchorSessionId]）。
     */
    suspend fun createRoom(context: Context, title: String, members: List<Pair<String, String>>): Room =
        withContext(Dispatchers.IO) {
            val host = NovelHostRuntime.port()
            val s = scheduler(context)
            val cleanTitle = title.trim()
            require(cleanTitle.isNotEmpty()) { "room title is blank" }
            members.forEach { (name, _) -> RoomNames.requireValid(name) }
            require(members.map { it.first.trim().lowercase() }.toSet().size == members.size) { "成员名字重复了" }
            require(members.isNotEmpty()) { "至少要有一个成员" }
            val modelId = host.defaultModelId()
            val anchorId = host.createSession(
                modelId = modelId,
                title = RoomNames.anchorTitle(cleanTitle),
                memoryEnabled = false,
            )
            var room = s.withEngine { createRoom(cleanTitle, anchorId) }
            for ((name, note) in members) {
                room = addMemberInternal(host, s, room, name, note, modelId)
            }
            anchors = anchors + (anchorId to room.id)
            room
        }

    suspend fun addMember(context: Context, roomId: String, name: String, note: String): Room =
        withContext(Dispatchers.IO) {
            val host = NovelHostRuntime.port()
            val s = scheduler(context)
            RoomNames.requireValid(name)
            val room = s.withEngineQuiet { room(roomId) } ?: error("room not found: $roomId")
            require(room.members.none { it.status != MemberStatus.REMOVED && it.displayName.equals(name.trim(), ignoreCase = true) }) {
                "已经有叫「${name.trim()}」的成员了"
            }
            addMemberInternal(host, s, room, name, note, host.defaultModelId())
        }

    private suspend fun addMemberInternal(
        host: NovelHostPort,
        s: RoomScheduler,
        room: Room,
        name: String,
        note: String,
        modelId: String,
    ): Room {
        val childId = host.createSession(
            modelId = modelId,
            title = RoomNames.memberTitle(name.trim(), room.title),
            memoryEnabled = false,
            parentSessionId = room.anchorSessionId,
        )
        return s.withEngine { addMember(room.id, name, childId, note) }
    }

    /** 群聊成员能选的模型（id → 名字），按设置里的顺序。 */
    data class ModelOption(val entryId: String, val name: String, val provider: String)

    fun modelOptions(context: Context): List<ModelOption> =
        NovelHostRuntime.port().modelOptions().map { opt ->
            ModelOption(opt.entryId, opt.name, opt.provider)
        }

    /**
     * [T-novel-room-model] 给成员换模型（[entryId] 为空 = 跟随默认）。
     * 存进房间；它没在想的话马上切它的会话，在想就等这轮完、下一轮开跑前再切。
     */
    fun setMemberModel(context: Context, roomId: String, memberId: String, entryId: String?) {
        val s = scheduler(context)
        val room = s.withEngine { setMemberModel(roomId, memberId, entryId) }
        val member = room.member(memberId) ?: return
        if (s.busy.value[roomId]?.contains(memberId) == true) return
        scope.launch { runCatching { syncModel(member.sessionId) } }
    }

    /** 成员会话的模型对齐到它该用的那个（每轮开跑前都对一次）。 */
    private suspend fun syncModel(sessionId: String) {
        val s = scheduler ?: return
        val member = s.withEngineQuiet {
            rooms().firstNotNullOfOrNull { r -> r.members.firstOrNull { it.sessionId == sessionId } }
        } ?: return
        val host = NovelHostRuntime.port()
        val target = RoomModelChoice.resolve(member.modelEntryId, host.visibleEntryIds(), host.defaultPrimaryGroupId())
        when (target) {
            is RoomModelChoice.Target.Entry -> host.syncMemberModel(sessionId, entryId = target.entryId, groupId = null)
            is RoomModelChoice.Target.Group -> host.syncMemberModel(sessionId, entryId = null, groupId = target.groupId)
            RoomModelChoice.Target.None -> Unit
        }
    }
}

/** 群聊的命名规则（纯函数，单测可测）。 */
object RoomNames {
    const val MAX_NAME = 16

    fun anchorTitle(title: String) = "群聊 · $title"

    fun memberTitle(name: String, roomTitle: String) = "$name · $roomTitle"

    /** 成员名：不能空、不能带 @ 和空白、最多 16 个字。 */
    fun problem(name: String): String? {
        val n = name.trim()
        return when {
            n.isEmpty() -> "名字不能空"
            n.length > MAX_NAME -> "名字最多 $MAX_NAME 个字"
            n.any { it == '@' || it == '＠' || it.isWhitespace() } -> "名字里不能有 @ 或空格"
            else -> null
        }
    }

    fun requireValid(name: String) {
        problem(name)?.let { throw IllegalArgumentException(it) }
    }
}
