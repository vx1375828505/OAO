package com.ai.assistance.quro.navigation

/**
 * [T-layer-decouple] App route table. Deep links and UI share this contract
 * so navigation parsing does not import Compose screens.
 */
object Routes {
    const val SESSION_LIST = "sessions"
    const val CHAT = "chat/{sessionId}"
    const val SETTINGS = "settings"
    const val PROVIDER_LIST = "providers"
    const val ADD_PROVIDER = "add_provider"
    const val PROVIDER_DETAIL = "provider/{instanceId}"
    /** [T-android-provider-voice] Read-only shadow Voice Service detail. */
    const val SHADOW_VOICE_DETAIL = "voice_service/{instanceId}"
    const val MODEL_GROUPS = "model_groups"
    const val MODEL_GROUP_DETAIL = "model_group/{groupId}"
    const val ADD_MODELS_TO_GROUP = "add_models_to_group/{groupId}"
    /** T185: picker that adds model *entries* to the agent-loop set. */
    const val ADD_MODELS_TO_AGENT_LOOP = "add_models_to_agent_loop"
    /** T185: picker that adds model *groups* to the agent-loop set. */
    const val ADD_GROUPS_TO_AGENT_LOOP = "add_groups_to_agent_loop"
    /** T171→T182: AGENT_LOOP_MODELS deprecated (the screen lived inside
     *  Settings, now the picker is a section inside ModelGroupsScreen).
     *  Route declared so any back-compat deep-link string from preview
     *  builds pops back instead of crashing. */
    const val AGENT_LOOP_MODELS = "agent_loop_models"
    const val MODEL_ENTRY_DETAIL = "model_entry/{instanceId}/{entryId}"
    const val ADD_CUSTOM_MODEL = "add_custom_model/{instanceId}"
    const val STORAGE = "storage"
    const val BACKUP = "backup"
    /**
     * [T-onboarding-restore-link] One-shot key the caller sets on its own
     * savedStateHandle before navigating to [BACKUP] to open on a given tab.
     * A handle value rather than a route argument: the BACKUP route string is
     * matched verbatim by getBackStackEntry / pop-to-BACKUP in the restore
     * browse flow, and an optional argument would change its pattern.
     */
    const val BACKUP_INITIAL_TAB_KEY = "backup_initial_tab"
    const val BACKUP_DESTINATIONS = "backup_destinations"
    const val BACKUP_HISTORY_DETAIL = "backup_history_detail"
    const val BACKUP_DESTINATION_BROWSE = "backup_destination_browse"
    const val RESTORE_BROWSE = "restore_browse"
    // [T-android-restore-server-list] The servers you can restore FROM, plus
    // an Add Server entry. Separate from BACKUP_DESTINATIONS, which is the
    // editable management screen for the same servers.
    const val RESTORE_SERVERS = "restore_servers"
    const val SESSION_STORAGE_DETAIL = "session_storage/{sessionId}"
    const val ROOTFS_MANAGEMENT = "rootfs_management"
    const val MIRROR_CATEGORY_DETAIL = "mirror_category/{categoryKey}"
    fun mirrorCategoryDetail(categoryKey: String) = "mirror_category/$categoryKey"
    const val FILE_BROWSER = "file_browser"
    const val FILE_PREVIEW = "file_preview"
    const val ENV_VARS = "env_vars"
    const val NETWORK = "network"
    // [FEAT-261021-04] The other pages of Settings > Network.
    const val NETWORK_TAILSCALE = "network_tailscale"
    const val NETWORK_PROXIES = "network_proxies"
    const val CONTAINER_DNS = "container_dns"
    const val SKILLS = "skills"
    const val SKILL_DETAIL = "skill/{skillId}"
    const val SKILL_FILE = "skill_file/{skillId}/{relativePath}"
    const val MINIS_SKILLS_BROWSER = "minis_skills_browser"

    fun skillDetail(skillId: String) = "skill/$skillId"
    fun skillFile(skillId: String, relativePath: String = "SKILL.md"): String {
        // Path may contain `/`, which the nav library treats as a route
        // separator. URL-encode so subdirectory paths survive a round-trip.
        val encoded = java.net.URLEncoder.encode(relativePath, "UTF-8").replace("+", "%20")
        return "skill_file/$skillId/$encoded"
    }
    const val TERMINAL = "terminal?initCommand={initCommand}&sessionId={sessionId}"
    fun terminal(initCommand: String? = null, sessionId: String? = null): String {
        // URLEncoder follows application/x-www-form-urlencoded — spaces become `+`.
        // Nav library only %-decodes the route, so `+` would reach the screen literally.
        // Replace `+` with `%20` so Nav decodes it back to a space.
        fun enc(v: String) = java.net.URLEncoder.encode(v, "UTF-8").replace("+", "%20")
        val params = buildList {
            if (initCommand != null) add("initCommand=${enc(initCommand)}")
            if (sessionId != null) add("sessionId=${enc(sessionId)}")
        }
        return if (params.isEmpty()) "terminal" else "terminal?${params.joinToString("&")}"
    }
    /** Chat-files browser: opens FileBrowser rooted at /var/minis for the session. */
    const val CHAT_FILES = "chat_files/{sessionId}?path={path}"
    /** [path]: optional Linux folder to open at (a tapped minis:// folder link). */
    fun chatFiles(sessionId: String, path: String? = null) =
        if (path == null) "chat_files/$sessionId" else "chat_files/$sessionId?path=${android.net.Uri.encode(path)}"
    /** [T-agent-transcript-page] Full-screen read-only agent (child) transcript. */
    const val AGENT_TRANSCRIPT = "agent_transcript/{sessionId}"
    fun agentTranscript(sessionId: String) = "agent_transcript/$sessionId"
    const val MEMORY = "memory"
    /** [T-p2-agent-settings] Settings › Agents. */
    const val AGENTS = "agents"
    // [T-sub-agents-v1] The roster the main model delegates to by name.
    const val SUB_AGENTS = "sub_agents"
    const val SUB_AGENT_DETAIL = "sub_agent/{agentId}"
    /** [T-tools-granular-switches] Settings > Agent Runtime > Tools. */
    const val AGENT_TOOLS = "agent_tools"
    /** [T-mcp-integration-android] MCP Integrations management screen. */
    const val MCP = "mcp"
    /** [T-soul-md] SOUL.md editor. */
    const val SOUL = "soul"
    const val MEMORY_FILE_EDIT = "memory_file/{fileName}/{isGlobal}"
    const val PERMISSIONS = "permissions"
    /**
     * T322 / [T-android-privileged-backend]: Shizuku-protocol manager
     * walkthrough — handles both Shizuku and AXManager (they share the same
     * binder protocol + client SDK).
     */
    const val SHIZUKU = "shizuku"
    /** T323: System Permissions (Accessibility service status, etc.). */
    const val SYSTEM_PERMISSIONS = "system_permissions"
    const val USAGE_STATS = "usage_stats"
    const val LOGS = "logs"
    const val LOG_DETAIL = "log_detail/{fileName}"
    /** [T-config-readable] Logs → Config Changes → one record. */
    const val CONFIG_AUDIT_DETAIL = "config_audit_detail/{auditId}"
    const val APPEARANCE = "appearance"
    const val BACKGROUND = "background"
    const val ABOUT = "about"
    const val ONBOARDING_MODELS = "onboarding_models"
    /** T219-2: Mount external folders settings + detail. */
    const val MOUNTED_FOLDERS = "mounted_folders"
    const val MOUNTED_FOLDERS_DETAIL = "mounted_folders_detail/{mountId}"
    fun mountedFoldersDetail(mountId: String) = "mounted_folders_detail/$mountId"
    /** T235: Shared folders (Shared / Skills / Memory) — fixed list. */
    const val SHARED_FOLDERS = "shared_folders"
    const val SHARED_FOLDERS_DETAIL = "shared_folders_detail/{folderId}"
    fun sharedFoldersDetail(folderId: String) = "shared_folders_detail/$folderId"
    /** [T-android-scheduled-tasks-design] Scheduled tasks list + editor. */
    const val SCHEDULED_TASKS = "scheduled_tasks"
    const val SCHEDULED_TASK_EDIT = "scheduled_tasks/edit?taskId={taskId}"
    fun scheduledTaskEdit(taskId: String? = null): String =
        if (taskId == null) "scheduled_tasks/edit" else "scheduled_tasks/edit?taskId=$taskId"
    // [T-android-scheduled-tasks-run-records] per-task execution log.
    const val SCHEDULED_TASK_RUNS = "scheduled_tasks/runs/{taskId}"
    fun scheduledTaskRuns(taskId: String): String = "scheduled_tasks/runs/$taskId"
    /** [T-novel-graph-v2] 小说关系图（Phase 6 v2）：作品列表 → 力导向画布。 */
    const val NOVEL_GRAPH = "novel_graph?workId={workId}"

    /** 从作品页直达某本书的关系图；不传就是作品列表。 */
    fun novelGraph(workId: String): String = "novel_graph?workId=${android.net.Uri.encode(workId)}"

    // [T-novel-workspace] 小说写作域：作品列表 → 卷/章节目录 → 正文编辑器。
    // workId / chapterId 是 UUID，仍按 modelEntryDetail 的既有做法做 Uri 编码，
    // 防止未来 id 形态变化（含 '/'）时路由分裂；接收端 Uri.decode 还原。
    const val NOVEL_WORKS = "novel_works"
    const val NOVEL_CHAPTERS = "novel_chapters/{workId}"
    const val NOVEL_EDITOR = "novel_editor/{workId}/{chapterId}"
    fun novelChapters(workId: String) = "novel_chapters/${android.net.Uri.encode(workId)}"

    /** [T-collab-feed] 协作动态（原任务栏）：总管派给子代理的活；从首页进入。 */
    const val NOVEL_TASKS = "novel_tasks"
    /** [T-collab-feed] 协作动态里的一件活：原话往来 + 留言。 */
    const val NOVEL_COLLAB = "novel_collab/{taskId}"
    fun novelCollab(taskId: String) = "novel_collab/${android.net.Uri.encode(taskId)}"

    // [T-novel-workspace-sections] 工作区板块页（资料目录树）与其中一个资料文件的只读查看。
    const val NOVEL_SECTIONS = "novel_sections/{workId}"
    const val NOVEL_SECTION_FILE = "novel_section_file/{workId}?path={path}"
    fun novelSections(workId: String) = "novel_sections/${android.net.Uri.encode(workId)}"
    fun novelSectionFile(workId: String, path: String) =
        "novel_section_file/${android.net.Uri.encode(workId)}?path=${android.net.Uri.encode(path)}"

    // [T-codex-host-mobile-ui] 独立「更多」收纳页 & 「项目」两级工作树路由。
    const val MORE_TOOLS = "more_tools"
    // [T-oao-plugin-system] Settings -> Plugins management & installed plugin feature screen.
    const val PLUGINS = "plugins"
    const val PLUGIN_FEATURE = "plugin_feature/{pluginId}"
    fun pluginFeature(pluginId: String) = "plugin_feature/${android.net.Uri.encode(pluginId)}"
    const val NOVEL_PROJECTS = "novel_projects"
    const val NOVEL_PROJECT_TREE = "novel_project_tree/{workId}"
    fun novelProjectTree(workId: String) = "novel_project_tree/${android.net.Uri.encode(workId)}"
    fun novelEditor(workId: String, chapterId: String) =
        "novel_editor/${android.net.Uri.encode(workId)}/${android.net.Uri.encode(chapterId)}"

    fun logDetail(fileName: String) = "log_detail/$fileName"
    fun configAuditDetail(auditId: String) = "config_audit_detail/$auditId"
    fun sessionStorageDetail(sessionId: String) = "session_storage/$sessionId"
    fun memoryFileEdit(fileName: String, isGlobal: Boolean) = "memory_file/$fileName/$isGlobal"
    fun chat(sessionId: String) = "chat/$sessionId"
    fun providerDetail(instanceId: String) = "provider/$instanceId"
    fun shadowVoiceDetail(instanceId: String) = "voice_service/$instanceId"
    fun modelGroupDetail(groupId: String) = "model_group/$groupId"
    fun addModelsToGroup(groupId: String) = "add_models_to_group/$groupId"
    // [T-android-model-entry-route-slash-crash] entryId is a composite key
    // "<instanceId>/<modelId>" (compositeEntryKey) — it CONTAINS a '/'. Left
    // raw, that slash splits the route into an extra path segment, so the
    // built route no longer matches the registered MODEL_ENTRY_DETAIL pattern
    // (model_entry/{instanceId}/{entryId}) and navigate() throws
    // IllegalArgumentException "destination … cannot be found" — a guaranteed
    // crash on tapping any model whose id carries a '/'. URL-encode it so the
    // slash becomes %2F (one segment); the receiver decodes it back.
    fun modelEntryDetail(instanceId: String, entryId: String) =
        "model_entry/${android.net.Uri.encode(instanceId)}/${android.net.Uri.encode(entryId)}"
    fun addCustomModel(instanceId: String) = "add_custom_model/$instanceId"
}
