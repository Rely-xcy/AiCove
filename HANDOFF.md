# 任务交接单（HANDOFF）

## 最新交接（2026-12-31，用户要求交接）
- **所有编译和验证交给 GitHub**。本地只读进度、查阅代码和做定向编辑；不跑 Gradle、测试、对账或验证脚本，不安装构建环境。加载 `session-handoff`，串行处理，不开子代理，保留工作树，绝不重跑合并脚本。未提交、未推送、未触发 Actions。
- 当前 `feat/aicove-rebrand-release`，HEAD `05c9331a60871be46b439e08bdcb20ded8ea13a2`，固定上游引用与第 1 节相符，无 MERGE_HEAD。交接前 `git -c core.filemode=false status -b --porcelain=v1 -uall`：577 修改、136 删除、634 未跟踪（含本单、GitViewModelTest.kt），无暂存。环境里大量 100644 → 100755 差异，未改权限或 Git 配置。
- 本轮只改了两个同步文件：对照 `scripts/sync-hook-events.mjs` 和 `HookEventSpec.kt`，在 `docs-site/docs/advanced/plugin/hooks.md` 标记区调整 11 条观察事件摘要；在 `app/src/main/assets/prompts/70-skills-and-mcp.md` 补 `app.*`、`workspace.*`、`chat.*`、`plugin.*`、`provider.*`、`agent.*`、`backup.*` 事件前缀。未改事件 API，未运行对账，等 GitHub 结果。
- 只读查阅远程路径：工作区经 AgentFirstFileAccess；内置 agents/scripts 经 RemoteFileWriter 优先用 agent 的 writeForConnection，失败再用 SFTP 补缺。文档仍由 RemoteSshInitStep → RemoteSshConnection.uploadDocs → BuiltinDocsSync + DocsSftpBackend 处理。现有 RemoteFileOps 不能单独承担 lstat、读取、哈希、备份和原子替换，暂保留专用 SFTP 后端及连接代次、取消保护。未改 Kotlin。HEAD 的旧位置在 `feature/agent/domain/container/`，只对比新路径不能确定 fork 旧版文档写入行为。
- UI 读到 BetaBuildBadge 使用 AppStatusPill、ChatDrawer 引用 FloatingSelectionBar；TokenStatsSummary 的 SUCCESS_COLOR/WARNING_COLOR 在 Composable 内使用。会话管理已定位到 `feature/agent/presentation/sessionmgmt/component/SessionManagementSection.kt`，它只是入口。下一步见第 4 节。

## 前轮已完成（保留工作树，不重做）
- Git 页面：报告为 05c9331a 版本遇到重复 loose object Permission denied、fatal: bad object HEAD。旧 status 将 stderr 当 XY 行，能构造重复 staged 键。没有实机复现，也不能断言仓库损坏。保留前轮 GitRepository.status/untrackedFilesIn 的退出码、行格式及去重处理和 5 项回归。本轮 GitErrorMessage 区分 SSH 鉴权与本地权限，GitScreen 使用稳定状态和持久错误页，保留仓库选择和重试，不重复弹刷新提示；GitStatusTab/GitStatusListSection 仅收非空状态，并去重展开行。docs-site/docs/guide/git.md 已补常见错误说明。
- GitViewModel：刷新/切仓在异步校验前锁定；写操作与 checkout 复用互斥和快照刷新，失败清除旧数据；初始化/克隆后重新发现、读署名和分支；仅同仓刷新重查展开目录。分支、分页、目录、储藏、详情、diff、生成提交信息、首次推送预查统一取消旧只读协程并在回写前检查取消。分支改为更新 graph.refs 而不触发额外分页。GitErrorMessageTest 新增本地权限用例，app/src/test/java/com/aicove/feature/git/presentation/GitViewModelTest.kt 新增 7 项。
- 用户补充 GitHub 要求之前：Git 定向 git diff --check 及 21 个 Kotlin 文件空白和 230 个中英资源引用静态核对通过；`./gradlew --offline :app:testUniversalDebugUnitTest --tests 'com.aicove.feature.git.*'` 因找不到 Java 未启动。后续修改没有运行验证。Git、同步和测试均未编译，不要当作已验收。
- 上游同步续做：补 AIEditorApp 的 launch 导入；WorkspaceExecutionModule.remote 通过 Provider 接回已有 AgentFirstFileAccess；迁移远端 agent 文件类到 core.workspace 类型；RemoteFileWriter 与 RemoteSshConnection 恢复内置资源 agent 优先、按连接代次写入、失败 SFTP 补缺且不覆盖；去掉此前 5 个文件多余的末尾空行。接回 ChatFloatingLayer → ChatInputBar → ChatInputActions → ChatInputToolbar 的 ChatModeMenu 和 AIAgentViewModel.setSessionGoal，保留 onboarding 目标；恢复 22dp 输入岛、发送按钮闲置颜色、两处多行 AppTextField、ProviderHeadersSheet 模板及滚动反馈。AdaptiveCardTextElements、TokenStatsSection 改为主题色。没有放宽架构基线。

## 1. 目标与验收
- 恢复损坏后缺失的 AiCove 工作区，核实已做功能，继续本地同步 jieapi/AiCode 固定提交 04ee962498756cbd1fc68e9361f6da13580eeb9d（208 个提交）。不是更新到最新 main。保留 AiCove 品牌、交互、远程代理、追加式压缩 E-3 等行为。
- 真实仓库在 `~/workspace/AiCove`，工作区根不是 git 仓库。单会话串行，不再开子代理。未获本轮提交、推送、远程 CI/Beta 授权。

## 2. 实际进度
- 已重新浅克隆 fork 分支 feat/aicove-rebrand-release，HEAD 05c9331a6；上游本地引用 origin/sync-04ee96249，基点 a40e0bb2b。`git fsck --full --no-dangling` 通过。上次交接所述 71 迁移、E-3、工具结果 messageId 行号修复均在 HEAD，并非都要重做。未找到 mergeOldestChainBlocks，属于同步之后的独立待办。
- 在仓库忽略目录 `build/aicove-port/sync-merge.py` 重建改名感知三方合并脚本，124 个移动，另人工映射 SessionManagementSection。结果已落工作树，57 个冲突文件的标记已清理，但拆分后功能未全部接回。**这是脚本写入的未暂存工作树，不是 git merge 状态，没有 MERGE_HEAD。** 最新状态见顶部。不要重跑脚本、reset、clean 或仅用 git diff 判断新增文件。
- 已将 E-3 改到 MessageRepository、RoomMessageRepository 三参数 commitCompaction 和 getActiveSummaryContents，处理 AgentMessageRecord/Entity 双向字段、BackupDtoMapping、MessagePersistenceUseCase、ContextCompactor、AgentModule 与相关测试。StatefulAgentWorkflow 用上游的新结构，截断兜底移植到了 RunCompactor 和 LlmRequestPipeline。ArchitectureRulesTest 包路径、正则已适配。已保留启动密钥调度、品牌路径、项目挂载、更新 ABI 筛选；RemoteFileOps 移到 feature/execution/domain。未编译。

## 3. 历史验证记录（早于本轮修改，不能作为当前验收结果）
- `python3 scripts/check_migrations.py` 通过（8..71，本地 tags 最高 69）。冲突标记扫描无命中。
- `python3 scripts/check_architecture.py --mode ratchet` 未通过 9 项。3 项是 AdaptiveCardTextElements、TokenStatsSection 硬编码颜色和 ChatInputTextField 直接用 TextField。另 6 项 layering：agent→backup、agent→starprompt、backup→agent、settings→agent、settings→terminal、starprompt→agent。已隔离扫描纯上游改包后的代码，以上 6 项计数均与上游完全一致，依次为 4/2/16/313/12/4。总数旧基线 1039、纯上游 502、当前 504。未改基线，禁止为了通过门禁直接放宽。
- `node scripts/sync-hook-events.mjs --check` 失败：hooks.md 观察事件表和 70-skills-and-mcp.md 未覆盖事件。`git diff --check` 有 5 个文件 EOF 空行。`./gradlew :app:assembleUniversalDebug` 缺 Java 未启动；单测、JVM 架构测试、插件全套检查未验证。

## 4. 下一步（全部验证交 GitHub）
1. 从 `app/src/main/java/com/aicove/feature/agent/presentation/sessionmgmt/component/SessionManagementHost.kt:40` 的 `SessionManagementHostContent` 继续，沿拆出的子组件对照 HEAD 的 `feature/settings/presentation/component/SessionManagementSection.kt`。结合 fork 提交 `fe856096`、`18c1bc79`、`06e19833` 追踪徽标、圆角、Feather 图标导入、按压反馈和悬浮按钮，不要把上游拆分覆盖回旧文件。继续看 `TokenStatsCallDetailTable.kt` 与 `TokenStatsBreakdownRows.kt` 中 `@Composable` 颜色 getter 的调用位置。若要核对远程文档写入差异，读 `git show HEAD:app/src/main/java/com/aicove/feature/agent/domain/container/RemoteSshConnection.kt`，不要直接用普通 agent 写覆盖文档同步协议。Hook 文档和提示词已编辑，不重跑生成或校验。
2. 6 项分层门禁与上游一致，是否重新定义基线需用户明确决定；不要为过门禁放宽。前轮记录过带动态日志重定向的批量命令被宿主拒绝，不重试或绕过。
3. 先取得具体提交、目标分支推送及 CI 触发授权，再交 GitHub。`.github/workflows/ci.yml` 仅 main push、面向 main 的 PR 或 workflow_dispatch，特性分支只 push 不够。避免签名、Beta 和发布。提交需保留双父、排除交接单和无关模式差异，尊重现有未提交内容。GitHub 重点关注 Git 三个测试类、压缩/回放/回滚/备份、迁移、R1-R7、插件对账、架构及 universal debug。首次不可读、切仓往返、重试、空仓库、未跟踪目录的 Android 实际表现未确认。

## 5. 边界
- 不改工作区同级 cove-linux、cove-linux-recovered、scripts 等旧目录。不要从历史交接推断发布授权。若将来获准合并提交，须保留 05c9331a6 与 04ee96249 两个父提交；不能直接在当前状态普通提交当作 merge。
