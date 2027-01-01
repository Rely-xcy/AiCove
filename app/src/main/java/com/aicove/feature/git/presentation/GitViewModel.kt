package com.aicove.feature.git.presentation

import android.content.Context
import android.content.res.Configuration
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicove.R
import com.aicove.core.util.FileLogger
import com.aicove.core.util.LineDiff
import com.aicove.feature.agent.domain.workflow.AgentWorkflow
import com.aicove.feature.git.domain.GitCommandFailureException
import com.aicove.feature.git.domain.GitOutputTooLargeException
import com.aicove.feature.git.domain.GitErrorMessage
import com.aicove.feature.git.domain.GitRepository
import com.aicove.feature.git.domain.model.GitBranch
import com.aicove.feature.git.domain.model.GitCommit
import com.aicove.feature.git.domain.model.GitFileChange
import com.aicove.feature.git.domain.model.GitGraph
import com.aicove.feature.git.domain.model.GitStash
import com.aicove.feature.git.domain.model.GitStatus
import com.aicove.feature.git.domain.model.GitTab
import com.aicove.feature.git.domain.model.GitTag
import com.aicove.feature.git.presentation.component.DiffData
import com.aicove.feature.git.presentation.component.DiffRow
import com.aicove.feature.git.presentation.component.highlightCode
import com.aicove.feature.git.presentation.component.inferSyntaxLanguage
import com.aicove.feature.settings.data.repository.ThemeSettingsRepository
import com.aicove.feature.settings.domain.model.AppThemeMode
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Git 页的 UI 状态与操作。
 *
 * 进入页面即 [refresh] 并发拉取 status/graph/remote，随后异步拉取全量分支/标签；每个写操作
 * （暂存/提交/拉取/推送）执行后自动刷新并通过 [GitUiState.toast] 反馈。[GitUiState.busy]
 * 守卫防止并发写操作相互踩踏。
 */
private fun GitGraph.toGitCommits() =
    commits.map { GitCommit(it.hash, it.shortHash, it.author, it.date, it.message) }

@HiltViewModel
class GitViewModel @Inject constructor(
    private val repository: GitRepository,
    @param:ApplicationContext private val context: Context,
    private val themeSettings: ThemeSettingsRepository,
    private val agentWorkflow: AgentWorkflow
) : ViewModel() {

    private companion object {
        const val TAG = "GitViewModel"
        /** diff 行数上限：超过则跳过 LCS，避免移动端 O(n·m) 内存压力。与 FileTools 对齐。 */
        const val MAX_DIFF_LINES = 2000
        /** 单行长度上限：超长单行（如压缩的 JSON）渲染会撑爆 Compose Constraints，直接降级提示。 */
        const val MAX_DIFF_LINE_LENGTH = 2000
        /** diff 两侧内容的来源标记，只进 [DiffData.oldRef]/[DiffData.newRef] 供排查，不展示给用户。 */
        const val REF_WORKTREE = "worktree"
        const val REF_INDEX = "index"
        const val REF_EMPTY = "empty"
    }

    data class GitUiState(
        val loading: Boolean = true,
        val notARepo: Boolean = false,
        /** 当前仓库可发现但无法读取时的持久错误；非 null 时禁止渲染旧仓库快照。 */
        val repoError: String? = null,
        val status: GitStatus? = null,
        val branches: List<GitBranch> = emptyList(),
        val commits: List<GitCommit> = emptyList(),
        /** 拓扑图视图：提交（含父哈希）+ 引用 + 泳道布局，供 LogTab 绘制彩色分支连线。 */
        val graph: GitGraph = GitGraph.EMPTY,
        val tags: List<GitTag> = emptyList(),
        val tab: GitTab = GitTab.STATUS,
        val busy: Boolean = false,
        val toast: String? = null,
        /** 是否已配置远程仓库，控制拉取/推送按钮可用性。 */
        val hasRemote: Boolean = false,
        /** 是否已配置全局署名 user.name（git config --global），控制提交按钮可用性；无署名提交会成为失败提交。 */
        val hasIdentity: Boolean = false,
        /** 工作区里发现的 git 仓库路径列表（根 + 一层子目录）。 */
        val repos: List<String> = emptyList(),
        /** 当前选中的 git 仓库路径；null 表示未选中（工作区根 + 子目录都非仓库）。 */
        val currentRepo: String? = null,
        /** 工作区根的一层直接子目录（仓库选择弹窗展示扫描范围）。 */
        val subdirs: List<String> = emptyList(),
        /** 当前工作区根路径（仓库选择弹窗的基准目录）。 */
        val workspaceRoot: String = "",
        /** 是否显示仓库选择弹窗。 */
        val repoPickerVisible: Boolean = false,
        /** 当前在详情弹层中查看的提交 hash；null 表示未打开。 */
        val commitDetailHash: String? = null,
        /** 已懒加载的提交文件清单，按 hash 缓存。 */
        val commitFiles: Map<String, List<GitFileChange>> = emptyMap(),
        /** 正在加载文件清单的提交 hash。 */
        val loadingCommit: String? = null,
        /** 正在分页加载更旧的提交（滚动到底触发）。不置 busy，避免阻塞写操作。 */
        val graphLoadingMore: Boolean = false,
        /** 全量分支/标签是否已加载（进入页面即后台拉取，不阻塞首屏；切 BRANCHES tab 时未完成则继续等）。 */
        val branchesLoaded: Boolean = false,
        /** 正在加载全量分支/标签。 */
        val branchesLoading: Boolean = false,
        /** 储藏列表。 */
        val stashes: List<GitStash> = emptyList(),
        /** 正在加载储藏列表。 */
        val stashesLoading: Boolean = false,
        /** 正在切换分支。 */
        val checkoutLoading: String? = null,
        /** 已展开的未跟踪目录 → 其下未跟踪文件清单。git status 把新目录折叠成一行，展开时按需查询。 */
        val untrackedDirFiles: Map<String, List<String>> = emptyMap(),
        /** 正在展开的未跟踪目录路径。 */
        val untrackedDirLoading: String? = null,
        /** 正在生成提交信息。 */
        val generatingCommitMessage: Boolean = false,
        /** 是否显示 diff 全屏页；进入即置 true，diffData 为 null 时页内显示加载中。 */
        val diffVisible: Boolean = false,
        /** 正在查看 diff 的文件路径；加载中（diffData 为 null）时供顶栏显示文件名。 */
        val diffPath: String? = null,
        /** diff 视图数据；非 null 时 diff 页渲染内容。 */
        val diffData: DiffData? = null
    ) {
        val idle: Boolean get() = !loading && !busy && checkoutLoading == null
        val ready: Boolean get() = idle && repoError == null && currentRepo != null && status != null && !notARepo
    }

    private val _state = MutableStateFlow(GitUiState(loading = false))
    val state: StateFlow<GitUiState> = _state.asStateFlow()
    private val reads = CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(viewModelScope.coroutineContext[Job]))

    private fun GitUiState.withoutSnapshot() = GitUiState(
        tab = tab, repos = repos, currentRepo = currentRepo, subdirs = subdirs, workspaceRoot = workspaceRoot
    )

    private fun GitUiState.stopReads(): GitUiState {
        reads.coroutineContext.cancelChildren()
        return copy(
            branchesLoading = false, graphLoadingMore = false, loadingCommit = null,
            stashesLoading = false, generatingCommitMessage = false, untrackedDirLoading = null,
            diffVisible = false, diffPath = null, diffData = null, repoPickerVisible = false, toast = null
        )
    }

    private fun <T> readRepo(
        load: suspend () -> T,
        onFailure: (Exception) -> Unit,
        onResult: (T) -> Unit
    ) {
        reads.launch {
            val result = try {
                load()
            } catch (e: Exception) {
                ensureActive()
                if (e is CancellationException) throw e
                onFailure(e)
                return@launch
            }
            // 命令后端可能在取消后仍返回结果，不能覆盖新仓库（包括切走再切回）。
            ensureActive()
            onResult(result)
        }
    }

    private fun friendlyError(error: Throwable): String {
        val raw = (error as? GitCommandFailureException)?.output ?: error.message.orEmpty()
        if (raw.isBlank()) return context.getString(R.string.common_error_unknown)
        return GitErrorMessage.friendly(context, raw).lineSequence().distinct().take(20).joinToString("\n").take(2000)
    }

    init { refresh() }

    /** 仓库快照：并发拉取 status/graph/remote（+可选 identity）的结果。不含全量分支/标签——
     * 那些在 [refresh] 成功后异步拉取（[loadBranches]），避免阻塞首屏。
     * graph 的 refs 标注只用本地分支（[repository.localRefsOnly]，亚秒级），远程/标签标注由 [loadBranches] 补全。 */
    private data class RepoSnapshot(
        val status: GitStatus,
        val graph: GitGraph,
        val hasRemote: Boolean,
        val hasIdentity: Boolean = false,
        val untrackedDirFiles: Map<String, List<String>> = emptyMap()
    )

    /** 并发拉取轻量快照：status + graph(本地 refs) + remote + 可选 identity。 */
    private suspend fun loadSnapshot(includeIdentity: Boolean, expanded: Set<String>): RepoSnapshot = coroutineScope {
        val s = async { repository.status() }
        val localRefs = async { repository.localRefsOnly() }
        val r = async { repository.hasRemote() }
        val id = async { if (includeIdentity) repository.getUserName().isNotBlank() else _state.value.hasIdentity }
        val g = async { repository.graph(refs = localRefs.await()) }
        val status = s.await()
        RepoSnapshot(status, g.await(), r.await(), id.await(), reloadExpandedUntrackedDirs(status, expanded))
    }

    /**
     * 刷新后重查已展开的未跟踪目录，保住展开态。只保留仍出现在 [GitStatus.untracked] 里的目录——
     * 目录被暂存或删除后就不该再留着陈旧的文件列表。
     */
    private suspend fun reloadExpandedUntrackedDirs(status: GitStatus, expanded: Set<String>): Map<String, List<String>> {
        val dirs = expanded.filter { it in status.untracked }
        if (dirs.isEmpty()) return emptyMap()
        return coroutineScope {
            dirs.map { dir -> dir to async { repository.untrackedFilesIn(dir) } }
                .associate { (dir, deferred) -> dir to deferred.await() }
        }
    }

    fun setTab(tab: GitTab) {
        _state.update { it.copy(tab = tab) }
        if (tab == GitTab.BRANCHES) loadBranches()
    }

    fun loadBranches() {
        val current = _state.value
        if (!current.ready || current.branchesLoading || current.branchesLoaded) return
        _state.update { it.copy(branchesLoading = true) }
        readRepo({ repository.loadAllRefs() }, { e ->
            _state.update {
                it.copy(branchesLoading = false, toast = context.getString(R.string.git_toast_load_branches_failed, friendlyError(e)))
            }
        }) { refs ->
            _state.update {
                it.copy(
                    branches = refs.branches, tags = refs.tags, graph = it.graph.copy(refs = refs.refsByCommit),
                    branchesLoading = false, branchesLoaded = true
                )
            }
        }
    }

    fun refresh() = startRefresh(null)

    fun switchRepo(path: String) = startRefresh(path)

    private fun startRefresh(path: String?) {
        if (!_state.value.idle) return
        val before = _state.value.stopReads()
        _state.value = before.withoutSnapshot()
        repository.notReadyHint()?.let { hint ->
            _state.update { it.copy(loading = false, repoError = hint) }
            return
        }
        viewModelScope.launch {
            if (path != null) {
                val failure = try {
                    if (repository.workspaceRoot() == before.workspaceRoot && repository.isGitRepo(path)) null
                    else context.getString(R.string.git_toast_not_repo)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    context.getString(R.string.git_toast_switch_repo_failed, friendlyError(e))
                }
                ensureActive()
                if (failure != null) {
                    _state.value = before.copy(toast = failure)
                    loadBranches()
                    return@launch
                }
                repository.setRepoPath(path)
                _state.update { it.copy(currentRepo = path, repos = (it.repos + path).distinct()) }
            }
            refreshSnapshot(before, discover = path == null)
        }
    }

    private suspend fun refreshSnapshot(before: GitUiState, discover: Boolean, feedback: String? = null): Boolean {
        try {
            if (discover) {
                val root = repository.workspaceRoot()
                val repos = repository.discoverRepos()
                val subdirs = repository.listSubdirectories()
                currentCoroutineContext().ensureActive()
                val path = repository.currentRepoPath?.takeIf { it in repos } ?: repos.firstOrNull()
                repository.setRepoPath(path)
                _state.update {
                    it.withoutSnapshot().copy(workspaceRoot = root, repos = repos, subdirs = subdirs, currentRepo = path)
                }
                if (path == null) {
                    _state.update { it.copy(loading = false, notARepo = true, toast = feedback) }
                    return false
                }
            }
            val sameRepo = before.currentRepo == _state.value.currentRepo && before.workspaceRoot == _state.value.workspaceRoot
            val expanded = if (sameRepo) before.untrackedDirFiles.keys else emptySet()
            val snap = loadSnapshot(includeIdentity = feedback == null || !sameRepo, expanded = expanded)
            currentCoroutineContext().ensureActive()
            _state.update {
                it.copy(
                    loading = false, busy = false, checkoutLoading = null, repoError = null, notARepo = false,
                    status = snap.status, commits = snap.graph.toGitCommits(), graph = snap.graph,
                    hasRemote = snap.hasRemote, hasIdentity = snap.hasIdentity, untrackedDirFiles = snap.untrackedDirFiles,
                    branchesLoaded = false, branches = emptyList(), tags = emptyList(), toast = feedback
                )
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is CancellationException) throw e
            val reason = friendlyError(e)
            val error = if (feedback == null) context.getString(R.string.git_toast_refresh_failed, reason)
            else context.getString(R.string.git_toast_action_refresh_failed, feedback) + "\n" + reason
            _state.update { it.withoutSnapshot().copy(loading = false, repoError = error) }
            return false
        }
        loadBranches()
        return true
    }

    private fun runAction(
        @StringRes nameRes: Int,
        action: suspend () -> String,
        createsRepo: Boolean = false,
        onComplete: (() -> Unit)? = null
    ) = performWrite(action, createsRepo = createsRepo, onComplete = onComplete) { reason ->
        val name = context.getString(nameRes)
        if (reason == null) context.getString(R.string.git_toast_action_success, name)
        else context.getString(R.string.git_toast_action_failed, name, reason)
    }

    private fun performWrite(
        action: suspend () -> String,
        createsRepo: Boolean = false,
        checkoutRef: String? = null,
        onComplete: (() -> Unit)? = null,
        feedback: (String?) -> String
    ) {
        val current = _state.value
        if (!current.idle || current.repoError != null) return
        if (createsRepo) {
            if (!current.notARepo || current.currentRepo != null) return
        } else if (!current.ready) return
        if (repository.currentRepoPath != current.currentRepo || repository.workspaceRoot() != current.workspaceRoot) {
            refresh()
            return
        }
        _state.value = current.stopReads().copy(busy = true, checkoutLoading = checkoutRef)
        viewModelScope.launch {
            val reason = try {
                action()
                null
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                friendlyError(e)
            }
            if (refreshSnapshot(current, discover = createsRepo, feedback = feedback(reason))) onComplete?.invoke()
        }
    }

    fun stage(path: String) = runAction(R.string.git_stage, { repository.stage(path) })
    fun unstage(path: String) = runAction(R.string.git_unstage, { repository.unstage(path) })
    fun stageAll() = runAction(R.string.git_action_stage_all, { repository.stageAll() })
    fun unstageAll() = runAction(R.string.git_action_unstage_all, { repository.unstageAll() })

    /**
     * 回退单个文件的改动。[staged] 为 true 时连已暂存内容一起还原到上次提交，否则只回退未暂存改动
     * （被删除的文件由此取回）。改动未提交过，回退后无法再找回，故 UI 侧须先二次确认。
     */
    fun revertFile(path: String, staged: Boolean) =
        runAction(R.string.git_action_revert, {
            if (staged) repository.revertToHead(path) else repository.revertWorktree(path)
        })

    /** 回退全部未暂存改动，已暂存内容保持不动。 */
    fun revertAllUnstaged() = runAction(R.string.git_action_revert_all, { repository.revertAllWorktree() })

    /** 删除未跟踪的文件或目录。这些文件从未提交过，删除后 git 无法恢复。 */
    fun deleteUntracked(path: String) =
        runAction(R.string.git_action_delete_file, { repository.deleteUntracked(path) })

    /**
     * 展开/收起一个折叠的未跟踪目录（`git status` 把新目录显示成 `dir/` 一行）。展开时按需查询目录下
     * 未跟踪文件，使其可单独查看差异或删除。不置 busy——只读查询不该阻塞写操作。
     */
    fun toggleUntrackedDir(dir: String) {
        val current = _state.value
        if (!current.ready) return
        if (dir in current.untrackedDirFiles) {
            _state.update { it.copy(untrackedDirFiles = it.untrackedDirFiles - dir) }
            return
        }
        if (current.untrackedDirLoading != null) return
        _state.update { it.copy(untrackedDirLoading = dir) }
        readRepo({ repository.untrackedFilesIn(dir) }, { e ->
            _state.update { it.copy(untrackedDirLoading = null, toast = friendlyError(e)) }
        }) { files ->
            _state.update { it.copy(untrackedDirFiles = it.untrackedDirFiles + (dir to files), untrackedDirLoading = null) }
        }
    }

    fun commit(message: String, amend: Boolean = false) =
        runAction(R.string.git_action_commit, { repository.commit(message, amend) })

    /**
     * 调用 AI 根据暂存差异生成提交信息。
     */
    fun generateCommitMessage(onResult: (String) -> Unit) {
        if (!_state.value.ready || _state.value.generatingCommitMessage) return
        _state.update { it.copy(generatingCommitMessage = true) }
        reads.launch {
            try {
                val diff = repository.diffForCommitMessage()
                ensureActive()
                if (diff.isBlank()) {
                    _state.update { it.copy(generatingCommitMessage = false, toast = context.getString(R.string.git_toast_no_diff_for_commit)) }
                    return@launch
                }
                val message = agentWorkflow.generateCommitMessage(diff)
                ensureActive()
                _state.update { it.copy(generatingCommitMessage = false) }
                if (!message.isNullOrBlank()) {
                    onResult(message)
                } else {
                    _state.update { it.copy(toast = context.getString(R.string.git_toast_generate_commit_failed)) }
                }
            } catch (e: Exception) {
                ensureActive()
                if (e is CancellationException) throw e
                _state.update { it.copy(generatingCommitMessage = false, toast = context.getString(R.string.git_toast_generate_commit_failed)) }
            }
        }
    }

    /** 在当前工作区执行 `git init` 初始化仓库；成功后 runAction 末尾自动刷新（notARepo 翻 false）。 */
    fun initRepo() = runAction(R.string.git_action_init, { repository.initRepo() }, createsRepo = true)

    /** 显示仓库选择弹窗（列出工作区发现的 git 仓库）。 */
    fun showRepoPicker() = _state.update { if (it.idle) it.copy(repoPickerVisible = true) else it }

    /** 关闭仓库选择弹窗。 */
    fun hideRepoPicker() = _state.update { it.copy(repoPickerVisible = false) }

    /** 在当前工作区克隆远程仓库；成功后 runAction 末尾自动刷新进仓库态。 */
    fun cloneRepo(url: String) = runAction(R.string.git_action_clone, { repository.cloneRepo(url) }, createsRepo = true)
    fun pull() {
        if (!_state.value.ready) return
        if (!_state.value.hasRemote) {
            _state.update { it.copy(toast = context.getString(R.string.git_toast_no_remote_pull)) }
            return
        }
        runAction(R.string.git_pull, { repository.pull() })
    }
    fun push(onPromptRenameMaster: () -> Unit = {}) {
        if (!_state.value.ready) return
        if (!_state.value.hasRemote) {
            _state.update { it.copy(toast = context.getString(R.string.git_toast_no_remote_push)) }
            return
        }
        readRepo({ repository.isFirstPushOfMaster() }, { e ->
            _state.update { it.copy(toast = friendlyError(e)) }
        }) { firstPush ->
            if (firstPush) onPromptRenameMaster() else pushDirectly()
        }
    }

    /** 用户在首次推送 master 时选择重命名为 main 并推送。 */
    fun pushRenameMasterToMain() =
        runAction(R.string.git_push, { repository.renameMasterToMainAndPush() })

    /** 用户在首次推送 master 时选择保留 master 直接推送。 */
    fun pushDirectly() =
        runAction(R.string.git_push, { repository.push() })

    /**
     * 打开某条提交的详情弹层。若文件清单尚未加载则懒加载（不置 [GitUiState.busy]，
     * 因为这是只读查看，不应阻塞 status/branches 的写操作）。
     */
    fun openCommitDetail(hash: String) {
        val current = _state.value
        if (!current.ready || current.commitDetailHash == hash) return
        _state.update { it.copy(commitDetailHash = hash) }
        if (hash in current.commitFiles) return
        _state.update { it.copy(loadingCommit = hash) }
        readRepo({ repository.commitFiles(hash) }, { e ->
            _state.update { if (it.loadingCommit == hash) it.copy(loadingCommit = null, toast = friendlyError(e)) else it }
        }) { files ->
            _state.update {
                it.copy(commitFiles = it.commitFiles + (hash to files), loadingCommit = it.loadingCommit?.takeUnless { id -> id == hash })
            }
        }
    }

    fun closeCommitDetail() = _state.update { it.copy(commitDetailHash = null) }

    fun consumeToast() = _state.update { it.copy(toast = null) }

    /**
     * 分页加载更旧的提交。UI 滚到底时调用：取已加载提交作为锚点，[repository.graphAppend] 用
     * `--skip` 取下一页并整体重算泳道布局，返回完整图直接替换 state.graph。不置 busy，避免阻塞写操作。
     * 守卫：正在加载或无更多时直接返回。失败 toast 提示且保留 hasMore 允许重试。
     */
    fun loadMoreCommits() {
        val current = _state.value
        if (!current.ready || current.graphLoadingMore || !current.graph.hasMore) return
        _state.update { it.copy(graphLoadingMore = true) }
        readRepo({ repository.graphAppend(current.graph.commits, current.graph.refs) }, { e ->
            _state.update {
                it.copy(graphLoadingMore = false, toast = context.getString(R.string.git_toast_load_more_failed, friendlyError(e)))
            }
        }) { graph ->
            _state.update {
                it.copy(graph = graph.copy(refs = it.graph.refs), commits = graph.toGitCommits(), graphLoadingMore = false)
            }
        }
    }

    fun checkoutBranch(ref: String, isRemote: Boolean = false) {
        performWrite({ repository.checkout(ref, isRemote) }, checkoutRef = ref) { reason ->
            if (reason == null) context.getString(R.string.git_toast_checkout_success, ref)
            else context.getString(R.string.git_toast_checkout_failed, reason)
        }
    }

    /**
     * 创建新分支。name 为新分支名；startPoint 为基准分支（null/空 → 从当前 HEAD）；
     * checkout=true 则创建并切换。复用 runAction：置 busy → 跑命令 → 刷新 → toast。
     */
    fun createBranch(name: String, startPoint: String?, checkout: Boolean) {
        if (name.isBlank()) return
        runAction(R.string.git_action_create_branch, { repository.createBranch(name, startPoint, checkout) })
    }

    /**
     * 安全删除本地分支（git branch -d）。未合并或为当前分支时 git 报错，经 runAction toast 透出。
     */
    fun deleteBranch(name: String) {
        if (name.isBlank()) return
        runAction(R.string.git_action_delete_branch, { repository.deleteBranch(name) })
    }

    /**
     * 删除远程分支（git push --delete）。会改远端，失败经 runAction toast 透出。
     */
    fun deleteRemoteBranch(ref: String) {
        if (ref.isBlank()) return
        runAction(R.string.git_action_delete_remote_branch, { repository.deleteRemoteBranch(ref) })
    }

    /**
     * 重命名本地分支（git branch -m）。当前分支也可重命名。失败经 runAction toast 透出。
     */
    fun renameBranch(oldName: String, newName: String) {
        if (oldName.isBlank() || newName.isBlank()) return
        runAction(R.string.git_action_rename_branch, { repository.renameBranch(oldName, newName) })
    }

    /**
     * 创建轻量标签（git tag <name>），指向当前 HEAD 或指定提交。失败经 runAction toast 透出。
     */
    fun createTag(name: String, commitHash: String? = null) {
        if (name.isBlank()) return
        runAction(R.string.git_action_create_tag, { repository.createTag(name, commitHash) })
    }

    /**
     * 重置当前分支到指定提交。
     */
    fun resetToCommit(commitHash: String, mode: String = "mixed") {
        if (commitHash.isBlank()) return
        runAction(R.string.git_reset_to_commit, { repository.resetToCommit(commitHash, mode) })
    }

    /**
     * 添加规则到 .gitignore。
     */
    fun addToGitignore(pattern: String) {
        if (pattern.isBlank()) return
        runAction(R.string.git_add_to_gitignore, { repository.addToGitignore(pattern) })
    }

    /**
     * 删除本地标签（git tag -d）。失败经 runAction toast 透出。
     */
    fun deleteTag(name: String) {
        if (name.isBlank()) return
        runAction(R.string.git_action_delete_tag, { repository.deleteTag(name) })
    }

    /**
     * 合并分支到当前分支。
     */
    fun mergeBranch(branch: String, noFf: Boolean = false) {
        if (branch.isBlank()) return
        runAction(R.string.git_action_merge, { repository.mergeBranch(branch, noFf) })
    }

    /**
     * 中止当前进行中的合并。
     */
    fun abortMerge() {
        runAction(R.string.git_action_abort_merge, { repository.abortMerge() })
    }

    /**
     * 加载储藏列表。
     */
    fun loadStashes() {
        if (!_state.value.ready || _state.value.stashesLoading) return
        _state.update { it.copy(stashesLoading = true) }
        readRepo({ repository.stashList() }, { e ->
            _state.update { it.copy(stashesLoading = false, toast = friendlyError(e)) }
        }) { list ->
            _state.update { it.copy(stashes = list, stashesLoading = false) }
        }
    }

    /**
     * 储藏工作区改动。
     */
    fun stashSave(message: String? = null, includeUntracked: Boolean = false) {
        runAction(R.string.git_action_stash, { repository.stashSave(message, includeUntracked) }) {
            loadStashes()
        }
    }

    /**
     * 弹出指定储藏（应用并删除）。
     */
    fun stashPop(index: String = "stash@{0}") {
        runAction(R.string.git_stash_pop, { repository.stashPop(index) }) {
            loadStashes()
        }
    }

    /**
     * 应用指定储藏（保留记录）。
     */
    fun stashApply(index: String = "stash@{0}") {
        runAction(R.string.git_stash_apply, { repository.stashApply(index) }) {
            loadStashes()
        }
    }

    /**
     * 丢弃指定储藏。
     */
    fun stashDrop(index: String) {
        runAction(R.string.git_stash_drop, { repository.stashDrop(index) }) {
            loadStashes()
        }
    }

    /**
     * 清空全部储藏记录。
     */
    fun stashClear() {
        runAction(R.string.git_stash_clear, { repository.stashClear() }) {
            loadStashes()
        }
    }

    /**
     * 退出 diff 视图，清空 diff 状态。
     */
    fun clearDiff() = _state.update { it.copy(diffVisible = false, diffPath = null, diffData = null) }

    /**
     * 加载某次提交中某文件的差异（改动前 vs 改动后）。
 * hash 为提交 hash，path 为文件路径。后台线程算 diff + 高亮，完成后填 diffData。
 */
    fun loadCommitFileDiff(hash: String, path: String) {
        loadDiff(path, "${hash}^", hash, repository::showFileContent)
    }

    /**
     * 加载工作区某文件的未暂存差异（HEAD vs 工作区当前内容）。
 * path 为文件路径。用 showFileContent("HEAD", path) 取版本库快照，用 worktreeFileContent(path) 取工作区当前内容。
 */
    fun loadWorktreeDiff(path: String) {
        loadDiff(path, "HEAD", REF_WORKTREE) { ref, p ->
            if (ref == REF_WORKTREE) repository.worktreeFileContent(p)
            else repository.showFileContent(ref, p)
        }
    }

    /** 加载某文件的暂存区差异（HEAD vs index）。 */
    fun loadStagedDiff(path: String) {
        loadDiff(path, "HEAD", REF_INDEX) { ref, p ->
            if (ref == REF_INDEX) repository.indexFileContent(p)
            else repository.showFileContent(ref, p)
        }
    }

    /**
     * 加载未跟踪文件的差异：版本库里没有任何版本，旧侧恒为空，整个文件按全新增呈现。
     */
    fun loadUntrackedDiff(path: String) {
        loadDiff(path, REF_EMPTY, REF_WORKTREE) { ref, p ->
            if (ref == REF_WORKTREE) repository.worktreeFileContent(p) else ""
        }
    }

    private fun loadDiff(
        path: String,
        oldRef: String,
        newRef: String,
        contentProvider: suspend (String, String) -> String
    ) {
        if (!_state.value.ready || _state.value.diffVisible) return
        _state.update { it.copy(diffVisible = true, diffPath = path, diffData = null) }
        readRepo({ computeDiff(path, oldRef, newRef, contentProvider) }, {
            if (_state.value.diffPath == path) {
                _state.update {
                    it.copy(diffVisible = false, diffPath = null, diffData = null, toast = context.getString(R.string.git_toast_diff_failed))
                }
            }
        }) { data ->
            _state.update { if (it.diffPath == path) it.copy(diffData = data) else it }
        }
    }

    /**
     * 取旧/新两份文件内容，用 [LineDiff] 算行级差异，对每行做语法高亮，组装成 [DiffData]。
 * 二进制文件（含 NUL 字节）或超大文件（任一侧超 [MAX_DIFF_LINES]）降级处理。
 * [contentProvider] 负责按 ref 取文件内容，供提交 diff 和工作区 diff 复用。
 */
    private suspend fun computeDiff(
        path: String,
        oldRef: String,
        newRef: String,
        contentProvider: suspend (String, String) -> String
    ): DiffData = withContext(Dispatchers.Default) {
        val oldContent: String
        val newContent: String
        try {
            oldContent = contentProvider(oldRef, path)
            newContent = contentProvider(newRef, path)
        } catch (e: GitOutputTooLargeException) {
            FileLogger.i(TAG, "文件过大，跳过 diff 内容: $path")
            return@withContext DiffData(path, oldRef, newRef, emptyList(), 0, 0, isLarge = true)
        }

        // 二进制检测：git show 对二进制文件返回乱码，直接看是否含 NUL。
        if (oldContent.contains('\u0000') || newContent.contains('\u0000')) {
            return@withContext DiffData(path, oldRef, newRef, emptyList(), 0, 0, isBinary = true)
        }

        val oldLines = oldContent.split('\n')
        val newLines = newContent.split('\n')
        if (maxOf(oldLines.size, newLines.size) > MAX_DIFF_LINES ||
            oldLines.any { it.length > MAX_DIFF_LINE_LENGTH } ||
            newLines.any { it.length > MAX_DIFF_LINE_LENGTH }
        ) {
            return@withContext DiffData(path, oldRef, newRef, emptyList(), 0, 0, isLarge = true)
        }

        val diffLines = LineDiff.diff(oldContent, newContent)
        val language = inferSyntaxLanguage(path)

        // 对旧/新文件整体各跑一次高亮，拿到全文的 token 区间；渲染时按行偏移截取对应 SpanStyle。
        // 语法主题跟随当前 UI 主题，避免深色模式下 light 主题的 token 色（如 = 和 {}）看不清。
        // 两侧并行算（高亮是 diff 耗时主体），整体已在 Default 线程池，不碰主线程。
        val darkMode = currentDarkMode()
        val (oldHighlighted, newHighlighted) = coroutineScope {
            val old = async { highlightCode(oldContent, language, darkMode) }
            val new = async { highlightCode(newContent, language, darkMode) }
            old.await() to new.await()
        }

        // 构建行号 + 高亮截取。oldLineOffsets/newLineOffsets 为每行在全文中的起始偏移。
        val oldOffsets = lineOffsets(oldContent)
        val newOffsets = lineOffsets(newContent)

        var oldNum = 0
        var newNum = 0
        val rows = diffLines.map { line ->
            val (oldN, newN) = when (line.type) {
                LineDiff.LineType.CONTEXT -> { oldNum++; newNum++; oldNum to newNum }
                LineDiff.LineType.REMOVE -> { oldNum++; oldNum to null }
                LineDiff.LineType.ADD -> { newNum++; null to newNum }
            }
            // 截取该行在高亮全文中的 SpanStyle。行索引 = 行号 - 1（0-based）。
            val highlighted = when (line.type) {
                LineDiff.LineType.REMOVE -> sliceLineHighlight(oldHighlighted, oldOffsets, oldN?.let { it - 1 })
                LineDiff.LineType.ADD -> sliceLineHighlight(newHighlighted, newOffsets, newN?.let { it - 1 })
                LineDiff.LineType.CONTEXT -> sliceLineHighlight(oldHighlighted, oldOffsets, oldN?.let { it - 1 })
            }
            DiffRow(line.type, line.text, highlighted, oldN, newN)
        }

        val added = rows.count { it.type == LineDiff.LineType.ADD }
        val removed = rows.count { it.type == LineDiff.LineType.REMOVE }
        return@withContext DiffData(path, oldRef, newRef, rows, added, removed)
    }

    /**
     * 当前实际深色模式：AUTO 跟随系统，与 MainActivity 里 AIEditorTheme 的 darkTheme 判定保持一致。
     */
    private suspend fun currentDarkMode(): Boolean {
        val themeMode = themeSettings.themeModeFlow.first()
        val systemDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return when (themeMode) {
            AppThemeMode.AUTO -> systemDark
            AppThemeMode.DARK -> true
            AppThemeMode.LIGHT -> false
        }
    }

    /**
     * 从全文高亮 AnnotatedString 中截取某行的 SpanStyle，返回只含该行文本+样式的新 AnnotatedString。
 * lineIndex 超出范围或高亮为 null 时返回 null（降级纯文本）。
 */
    private fun sliceLineHighlight(
        highlighted: androidx.compose.ui.text.AnnotatedString?,
        offsets: IntArray,
        lineIndex: Int?
    ): androidx.compose.ui.text.AnnotatedString? {
        if (highlighted == null || lineIndex == null || lineIndex < 0 || lineIndex >= offsets.size) return null
        val start = offsets[lineIndex]
        val end = if (lineIndex + 1 < offsets.size) offsets[lineIndex + 1] - 1 else highlighted.length
        if (start >= highlighted.length || end <= start) return null
        return highlighted.subSequence(start, end)
    }

    /** 计算每行在全文中的起始偏移（含末行后的虚拟偏移 = 全文长度）。 */
    private fun lineOffsets(text: String): IntArray {
        val lines = text.split('\n')
        val offsets = IntArray(lines.size + 1)
        var pos = 0
        for (i in lines.indices) {
            offsets[i] = pos
            pos += lines[i].length + 1 // +1 为换行符
        }
        offsets[lines.size] = pos
        return offsets
    }
}
