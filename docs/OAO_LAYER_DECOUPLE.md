# OAO 分层解耦 · 依赖图与本轮切口

基线：前端候选 `#73` `0e61c82019cc07b01183b105d3191c4bf4933c40`。本文件只记录依赖事实和本轮实际拆开的边界，不改产品设计、权限、数据格式、签名。

## 依赖方向（按包，文件数）

界面 `ui` 向下依赖：`data` 86、`core` 21、`agent` 20、`sandbox` 14、`provider` 12。这是正常方向。

不合理的反向依赖（非界面包引用 `ui`）：

| 来源 | 原先伸进界面的符号 | 风险 |
|---|---|---|
| `data/session/SessionDeleter` | `ChatViewModelStore.release` | 删会话必须丢掉界面缓存，数据层却绑死聊天 UI |
| `sandbox/offload/BrowserCliPools` | `ChatViewModelStore.existing` | 浏览器 CLI 为找标签池去读聊天 ViewModel |
| `config/ConfigBuiltins` | `ChatViewModelStore.activeSessionId`、Appearance 键、文件浏览器 ViewModel 常量 | 配置读写绑死界面常量 |
| `deeplink/DeepLinkHandler` | `ui.navigation.Routes` | 深链解析绑死导航 Compose 文件 |
| `i18n/LocaleWrap`、`speech` | Appearance 语言键 | 启动语言绑死设置页 |
| `notification/BackgroundTurnOutcome` | `ChatMessage` | 后台通知结果绑死聊天气泡模型 |
| `service` 通知/悬浮窗 | 聊天工具标题、图标、强调色、深色面板色 | 系统通知绑死聊天 UI 工具函数 |
| `speech/correction` | `ChatMessage`、`TitleCandidates` | 语音纠错绑死聊天气泡和标题候选 |
| `sandbox/PRootKernel` | `MirrorSpeedTestViewModel` | 内核启动绑死镜像设置页 |
| `agent/ToolLoopDetector` | `ToolTitleReminder` | 工具循环绑死聊天 UI 文案 |
| `agent/jobs/HelperRunner` | `ChatMessage` / `ToolBlockStatus` | 子代理收尾绑死聊天气泡 |
| `backup/BackupImporter` | 设置页 `categoryNameRes` | 恢复进度绑死备份设置界面 |
| `browser/BrowserUseManager` | `WebViewRenderProcess`、`BrowserExternalSchemeHandler` | 无头浏览器绑死界面 WebView 辅助 |
| `scheduled/ScheduledAgentRunner` | `ChatViewModelStore.PoolKind` | 定时任务绑死聊天 ViewModel 缓存 |

界面直接打开数据库：

- 原先 `NovelTaskBoardScreen` / `NovelCollabDetailScreen` 调用 `AppDatabase.agentRuntimeDao()`，已改走 `CollabFeed`。
- 作品页跨天接续、子会话恢复、备份恢复也不再自己打开 `AppDatabase`。
- 会话列表、存储页、聊天 ViewModel 仍直接使用 Room 实体和 `chatRepository.dao`。这一层还没拆，避免为形式分层重写列表模型。

小说领域 `core/novel` 仍依赖 Android `Context`、`MinisApp`、无头聊天和 Agent 回合类型。写作群、章节工作流、关系图生成走这条链。本轮不重写这些运行时。

`ChatViewModel` 仍是聊天、工具循环、会话状态的汇合点。本轮只把它对通知结果的输入收成与界面无关的回合摘要，不拆这个大文件。

## 本轮已落地

1. `SessionRuntime` 端口：删除会话、当前会话、浏览器标签池不再从数据/配置/沙箱导入 `ui.chat`。
2. 路由表搬到 `navigation.Routes`；`ui.navigation.Routes` 留类型别名，旧导入不用改。
3. Appearance 键与文件浏览器 prefs 抽到非界面包；设置页保留原常量名。
4. 后台回合结果改为 `TurnMessage`，不再依赖 `ChatMessage`。
5. 协作动态界面改走 `CollabFeed`，不再自己打开 `AppDatabase`。
6. 通知和悬浮窗改走 `ToolPresentation`。
7. `FolderOfferFormat`、`InlineHtmlTags`、`wireFormatSummary`、`AutoRetryDelays` 移出 UI 包。
8. 语音纠错改读 `CorrectionTurn`；标题候选搬到 `provider.TitleCandidates`。
9. 镜像目录和启动重放搬到 `sandbox.mirror`；内核启动不再调用设置页 ViewModel。
10. `ToolTitleReminder` 搬到 `agent`；子代理收尾改读 `SubAgentBubble`。
11. 备份分类名、WebView 渲染进程处理和外部 scheme 路由移出 UI 包。
12. 定时任务通过 `HeadlessChatRunner.childViewModelFor` 取子会话，不再点名 `ChatViewModelStore`。
13. 作品页跨天接续、子会话恢复改走 `CollabFeed`；备份恢复改走 `BackupImporter.open`。界面不再直接 `AppDatabase.getInstance`。

组合根 `MinisApp` / `MainActivity`、debug 入口、以及本身就是界面的 `webapp` 仍引用 UI。这是装配和调试路径，不是下层反向依赖。

## 仍未拆

- 会话列表/聊天对 Room 实体和 `chatRepository.dao` 的直接使用
- `core/novel` 对 Android 与 Agent 运行时的依赖
- `ChatViewModel` 体量
- debug 包对聊天 ViewModel 的依赖（调试入口，不进用户路径）
- 真机：聊天、写作群、主/子会话、项目树、正文/草稿、设置、插件、权限、旧数据

## 第四轮解耦完成（`cursor/oao-layer-decouple-a76c`，PR #74 续作）

- **`core/novel` 彻底脱离宿主/界面/调试/DAO**：
  - 新增 [`NovelHostPort` / `NovelHostRuntime`](../app/src/main/java/com/ai/assistance/quro/core/novel/NovelHostPort.kt)，宿主侧在 `AppNovelHostPort.kt` 实现并在 `MinisApp.onCreate()` 绑定。
  - `NovelSupervisorMode`、`NovelPacks`、`RelationGraphGenerator`、`HandoffRuntime`、`RoomRuntime` 全部改走 `NovelHostRuntime`，不再引用 `MinisApp`、`HeadlessChatRunner`、`ChatViewModel` 或 `.dao`。
  - `NovelFontStore.kt` 移除 `androidx.compose.ui.text.font.FontFamily` 与 `Typeface` 依赖；字体构建留在 `ui/novel/NovelMotion.kt`。
  - 新增 [`NovelHostPortTest`](../app/src/test/java/com/openminis/app/core/novel/NovelHostPortTest.kt) 注入假实现验证交接、关系图、群模型选项、总管开关与未绑定保护。
- **UI 层与 ViewModel 清除全部 `ChatDao` / `.dao` / `CollabFeed.dao` 直连**：
  - `ChatRepository` 补齐 `listSessions`、`listRecentMovableSessions`、`earliestCreatedAt`、`updateMemoryEnabled`、`updateThinkingOverride`、`updatePinnedAt`、`updateSource`、`updateLastMessage`、`deleteMessages` 及 compact marker 读写方法；`UsageReportLoader` 新增 `ChatRepository` 重载。
  - `CollabFeed` 补齐基于 `Context` 的 `loadBoard` / `loadDetail` / `carryOverCount` / `insertUserNote` / `findTaskForChild` / `grantedToolsForResume`。
  - `AppNavigation`、`StorageManagementScreen`、`StorageUsageViewModel`、`UsageStatsScreen`、`MoveToSessionSheet`、`SessionListViewModel`、`ScheduledTasksViewModel`、`ChatShareContent`、`NovelWorksScreen`、`NovelTaskBoardScreen`、`NovelCollabDetailScreen`、`ChatViewModel` 全部切离 `.dao` / `ChatDao` / `CollabFeed.dao`。
- **`ChatViewModel.kt` 独立助手拆出成文件**：
  - 从 `ChatViewModel.kt` 尾部拆出 `ChatPartsJson.kt`、`ChatHistoryRebuild.kt`、`ChatAttachmentIngest.kt`、`RequestContextBuilder.kt`、`BrowserArtifacts.kt`、`ToolResultWrap.kt`（21047 → 19309 行），同步更新 12 处测试文件的源码断言目标。
- **`LayerBoundaryTest` 守卫加固**：
  - 静态强制 `ui/` 不得出现 `ChatDao`、`AppDatabase`、`CollabFeed.dao(` 与 `.dao`；`core/novel/` 不得出现 `MinisApp`、`debug`、`ui`、`androidx.compose`、`ChatDao`、`AppDatabase`、`.dao`。
## 6. 第五轮最终针对性收口（聊天状态 / 工具执行 / 模型路由 / 会话生命周期）

依据 2026-12-29 群安排，在 PR #74 `c973653` 基础上对 `ChatViewModel.kt`（19,309 行 → 17,049 行）剩余横切耦合完成面向稳定接口与独立模块的针对性抽离，不改产品行为、权限、数据格式、包名与签名：

### 6.1 抽离模块与宿主接口（`ui/chat/`）
1. **工具分发与执行：`ChatToolHost` + `ChatToolExecutor.kt`（728 行）**
   - 抽离内置工具 `execute` 分发、写入审批校验、Shell 前置取消/bash 按需探测自愈/逐行输出回调、`read_image` 视觉组描述与无状态 `Companion.visionPlaceholderFor`、浏览器工具与产物持久化、`memory_write`/`memory_get`（复用 `runMemoryWrite` / `runMemoryGet` 消除重复）。
   - 通过窄接口 `ChatToolHost` 向 `ChatViewModel` 取用会话标识、写入授权集合、记忆状态、`LiveTurnGuard`、`ForegroundToolInterrupts` 与 UI 更新回调。
2. **聊天状态与实体映射：`ChatMessageEntityMapper.kt`（316 行）**
   - 无状态 `internal object`，完全不依赖 `ChatViewModel` 或数据库句柄。
   - 承载 `toChatMessages`（`toolResult` 回填、工具耗时恢复、取消标记判定、连续 assistant 回合折叠与空载体/报错载体筛选）、`stripSystemReminders`、`stripAttachedFilesXml`、`extractPartialStringValue`、`friendlyToolTitle` 与 `parseToolParams`。
3. **模型分组与回退路由：`SessionModelRoutingHost` + `SessionModelRouter.kt`（433 行）**
   - 抽离 `restoreFromBinding`、`resolveProviderFromGroup`、`applyNewChatDefaultModel`、`applyGroupSelection`、`prepareEntryPick`/`commitEntryPick`、`persistBinding`、`buildFallbackProviders`、`unavailableGroupMembers`、`resolveNextFallbackProvider` 与 `adoptLoopFallbackBinding`（保持用户中途切模型 `fallbackMayRebindSession` 保护与 `EntryPick` 实例凭据校验不变）。
4. **会话生命周期与标题生成：`ChatSessionLifecycle.kt`（577 行）**
   - `DraftResourceMigrator`：草稿 `__new__` 升格真实会话后的图片媒体与浏览器产物目录迁移。
   - `CompactMarkerRestorer`：Phase 2.5 压缩标记锚定（`anchorByCreatedAt`）、v1→v2 自愈写回（`rewriteMarkerForHeal`）与消息灰化分隔线插入（`applyGraying`）。
   - `ChatSessionTitleHost` + `ChatSessionTitleRunner`：标题与自动分组候选行走、`parseTitleResponse` 解析及首条用户消息兜底回写。

### 6.2 兼容性与单测护栏
- **构造顺序与 Unsafe/反射兼容**：`toolExecutor`、`modelRouter`、`titleRunner` 在 `ChatViewModel.kt` 中均以 `by lazy` 声明在 `init {}` 之前，符合 `ViewModelInitOrderTest`；`visionPlaceholderFor` 与 `persistBrowserArtifact`/`linuxPathToMinisURL` 保留兼容委托供 `ImageRealInvarianceTest` 与 `CtxInvarianceTest` 的 `Unsafe`/反射调用命中。
- **源码守卫同步迁移（不降强度）**：同步将 `ShellStopBeforeStartTest`、`StopLateWriteTest`、`ShellParityFixesTest`、`Review0923A11yHelperSessionTest`、`ImageRealFactsTest`、`ToolDurationPersistTest`、`UsageCapsuleLiveStampTest`、`FallbackRespectsUserSwitchTest`、`SwitchModelGhostRetryTest`、`FallbackTriggerClassificationTest`、`GroupResolveCredentialFilterTest`、`TitleCandidatesTest`、`AutoGroupFolderTitlesTest`、`ChatTitleFollowsStoreTest`、`GlobalShellThrottleTest`、`SkillScanParityTest`、`UserAskCenterTest`、`UserAskDeferredDeliveryTest`、`UserAskRecoveryTest`、`UserAskReviewFixesTest`、`OpenCodeSessionHeaderTest`、`ProviderEntryRulesTest`、`ErrorPersistCurrentTurnTest` 对迁移片段的断言改指向对应新文件，维持全部原有契约与数量断言。
- **新增解耦行为单测**：新增 [`ChatPortsDecouplingTest.kt`](file:///home/antigravity/vx1375828505/OAO/app/src/test/java/com/openminis/app/ui/chat/ChatPortsDecouplingTest.kt)（592 行），以假宿主端口 + Room 内存库验证实体折叠与耗时还原、压缩标记 v1→v2 自愈、标题 JSON/半截正则/纯文本降级解析、记忆工具门禁与记录、`SessionModelRouter` 不可用成员跳过与用户中途切模型不覆盖绑定等真实逻辑。
