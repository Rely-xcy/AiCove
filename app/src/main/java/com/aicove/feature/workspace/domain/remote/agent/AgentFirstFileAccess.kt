package com.aicove.feature.workspace.domain.remote.agent

import com.aicove.feature.workspace.domain.AgentConfigKind
import com.aicove.feature.workspace.domain.FileAccessProvider
import com.aicove.feature.workspace.domain.FileEntry
import com.aicove.feature.workspace.domain.RemoteSftpFileAccess
import java.io.File
import java.io.InputStream
import java.nio.charset.Charset

/**
 * 远程文件访问的入口：**agent 就绪就走 agent，没就绪或 agent 传输层出错就退回 SFTP**。
 *
 * 为什么单独一层：本类是注册进 Hilt 的单例，[com.aicove.feature.agent.domain.container.BuiltinRemoteSshBackend]
 * 的 `fileAccess` 每次返回的都是同一个实例（`DelegatingFileAccess.ensureSameBackend` 用 `===` 比对），
 * 而真正的 [RemoteAgentFileAccess] 是「每次现造一个」的薄装饰器（只包三根引用，构造 O(1)），
 * 所以这层做的是「按当前会话决定给谁」，不缓存 agent 实现，省掉重连后失效的麻烦。
 *
 * 哪一步退回：
 * - 取不到会话（没连上 / 架构不支持 / 还没预热完）→ 直接用 SFTP；
 * - [RemoteAgentException]（传输层：超时、断链、握手失败）→ 记一条 warn 再走 SFTP 重试一次；
 * - 业务性错误（ENOENT、EACCES、EEXIST…）不退回：它们由 agent 路径照常抛出，语义与 SFTP 一致。
 *
 * `agentConfigSnapshot` 这几个配置快照接口 agent 协议没有对应 op（默认实现返回 null 会把
 * SFTP 侧的缓存关掉），一律直接转发给 SFTP。
 */
class AgentFirstFileAccess(
    private val sftp: RemoteSftpFileAccess,
    /** 当前 agent 会话的来源：就绪则返回会话，否则 null（此时退回 SFTP）。 */
    private val sessionSource: () -> RemoteAgentSession?
) : FileAccessProvider {

    /** 当前该用的实现：agent 就绪则现造一个装饰器，否则直接用 SFTP。 */
    private fun active(): FileAccessProvider {
        val session = sessionSource() ?: return sftp
        return RemoteAgentFileAccess(
            delegate = sftp,
            session = session,
            home = session.capabilities?.home.orEmpty()
        )
    }

    /**
     * 走一次 agent 路径；传输层异常（[RemoteAgentException]）退回 SFTP 重试。
     * 业务异常（NoSuchFileException / FileAlreadyExistsException / 其它 IOException）原样抛出。
     */
    private inline fun <T> run(block: (FileAccessProvider) -> T): T {
        val agent = active()
        if (agent === sftp) return block(sftp)
        return try {
            block(agent)
        } catch (e: RemoteAgentException) {
            com.aicove.core.util.FileLogger.w(
                TAG,
                "agent 请求失败，退回 SFTP: ${e.message}"
            )
            block(sftp)
        }
    }

    // ---- 配置快照：agent 协议没有，直接交给 SFTP ----

    override fun agentConfigSnapshot(
        path: String,
        kind: AgentConfigKind,
        forceRefresh: Boolean
    ): com.aicove.feature.workspace.domain.AgentConfigSnapshot? =
        sftp.agentConfigSnapshot(path, kind, forceRefresh)

    override fun cachedAgentConfigSnapshot(
        path: String,
        kind: AgentConfigKind
    ): com.aicove.feature.workspace.domain.AgentConfigSnapshot? =
        sftp.cachedAgentConfigSnapshot(path, kind)

    override fun invalidateAgentConfigCache(path: String?) = sftp.invalidateAgentConfigCache(path)

    // ---- 读 ----

    override fun readFile(path: String): String = run { it.readFile(path) }

    override fun readLines(path: String): Sequence<String> = run { it.readLines(path) }

    override fun readBytes(path: String): ByteArray = run { it.readBytes(path) }

    override fun readBytes(path: String, maxBytes: Long): ByteArray = run { it.readBytes(path, maxBytes) }

    override fun exists(path: String): Boolean = run { it.exists(path) }

    override fun isDirectory(path: String): Boolean = run { it.isDirectory(path) }

    override fun isFile(path: String): Boolean = run { it.isFile(path) }

    override fun fileSize(path: String): Long = run { it.fileSize(path) }

    override fun lastModified(path: String): Long = run { it.lastModified(path) }

    override fun fingerprint(path: String): String? = run { it.fingerprint(path) }

    override fun permissions(path: String): String = run { it.permissions(path) }

    override fun listFiles(path: String): List<FileEntry> = run { it.listFiles(path) }

    override fun listFilesRecursive(path: String, maxDepth: Int): List<String> =
        run { it.listFilesRecursive(path, maxDepth) }

    override fun resolvePath(path: String, followFinalLink: Boolean): String =
        run { it.resolvePath(path, followFinalLink) }

    // ---- 写 ----

    override fun writeFile(path: String, content: String, overwrite: Boolean, encoding: Charset) =
        run { it.writeFile(path, content, overwrite, encoding) }

    override fun writeBytes(path: String, bytes: ByteArray, overwrite: Boolean) =
        run { it.writeBytes(path, bytes, overwrite) }

    override fun writeStream(path: String, input: InputStream, overwrite: Boolean): Long =
        run { it.writeStream(path, input, overwrite) }

    override fun mkdirs(path: String) = run { it.mkdirs(path) }

    override fun delete(path: String) = run { it.delete(path) }

    override fun deleteRecursively(path: String) = run { it.deleteRecursively(path) }

    override fun rename(path: String, newPath: String) = run { it.rename(path, newPath) }

    override fun copy(path: String, newPath: String, overwrite: Boolean) =
        run { it.copy(path, newPath, overwrite) }

    override fun move(path: String, newPath: String, overwrite: Boolean) =
        run { it.move(path, newPath, overwrite) }

    override fun copyToLocal(path: String): File = run { it.copyToLocal(path) }

    override fun parentPath(path: String): String? = run { it.parentPath(path) }

    override fun toDisplayPath(path: String): String = run { it.toDisplayPath(path) }

    private companion object {
        const val TAG = "AgentFirstFileAccess"
    }
}
