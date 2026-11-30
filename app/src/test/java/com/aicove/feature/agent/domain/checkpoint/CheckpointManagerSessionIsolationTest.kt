package com.aicove.feature.agent.domain.checkpoint

import android.content.ContextWrapper
import com.aicove.core.lifecycle.ActiveExecutionTarget
import com.aicove.core.lifecycle.ExecutionBackend
import com.aicove.core.lifecycle.ExecutionEnvironment
import com.aicove.core.lifecycle.ExecutionTargetIdentity
import com.aicove.core.lifecycle.ExecutionTargetUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import com.aicove.feature.agent.data.local.dao.CheckpointDao
import com.aicove.feature.agent.data.local.entity.CheckpointEntity
import com.aicove.feature.agent.data.local.entity.CheckpointFileSnapshotEntity
import com.aicove.feature.agent.domain.tool.FileVersionRegistry
import com.aicove.feature.agent.domain.tool.WorkspaceFileLock
import com.aicove.feature.workspace.domain.FileAccessProvider
import com.aicove.feature.workspace.domain.FileEntry
import com.aicove.feature.workspace.domain.sha256Fingerprint
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.nio.charset.Charset

/**
 * 活动 checkpoint 的会话归属。
 *
 * 回归点：活动 checkpoint 曾是全局单字段，会话 B 发消息会覆盖会话 A 的活动 checkpoint，
 * A 之后写文件产生的快照被挂到 B 名下；B 一撤销就把 A 已写盘的文件还原或删除
 * （表现为「写盘成功但文件消失」的幽灵文件）。
 */
class CheckpointManagerSessionIsolationTest {

    private val root: File = File(System.getProperty("java.io.tmpdir"), "cp-test-${System.nanoTime()}").apply { mkdirs() }
    private val filesDir = File(root, "files").apply { mkdirs() }
    private val workspace = File(root, "workspace").apply { mkdirs() }

    private val dao = FakeCheckpointDao()
    private val fileAccess = LocalFileAccess()
    private val versions = FileVersionRegistry()
    private val environment = ExecutionEnvironment()
    private val identity = ExecutionTargetIdentity("local-A", workspace.absolutePath, ExecutionBackend.LOCAL)
    private val target = runBlocking { requireNotNull(environment.transition { identity }) }
    private val manager = CheckpointManager(
        FakeContext(filesDir),
        dao,
        fileAccess,
        WorkspaceFileLock(),
        versions,
        environment
    )

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun restoringOtherSession_doesNotRevertModifiedFile() = runBlocking {
        val path = File(workspace, "a.txt").apply { writeText("original") }.absolutePath

        manager.createCheckpoint("sessionA", "msgA", "A 的请求", target)
        val cpB = manager.createCheckpoint("sessionB", "msgB", "B 的请求", target)

        // A 的 Agent 在 B 发过消息之后才动文件
        manager.beforeFileModified("sessionA", path)
        fileAccess.writeFile(path, "A 的新内容", overwrite = true)

        val restored = manager.restoreCodeToCheckpoint("sessionB", cpB.id, target)

        assertEquals(0, restored.restored)
        assertEquals("A 的新内容", File(path).readText())
    }

    @Test
    fun restoringOtherSession_doesNotDeleteCreatedFile() = runBlocking {
        val path = File(workspace, "new.txt").absolutePath

        manager.createCheckpoint("sessionA", "msgA", "A 的请求", target)
        val cpB = manager.createCheckpoint("sessionB", "msgB", "B 的请求", target)

        manager.beforeFileModified("sessionA", path)
        fileAccess.writeFile(path, "A 新建的文件", overwrite = true)

        manager.restoreCodeToCheckpoint("sessionB", cpB.id, target)

        assertTrue(File(path).exists())
        assertEquals("A 新建的文件", File(path).readText())
    }

    @Test
    fun restoringOwnSession_revertsAndDeletes() = runBlocking {
        val modified = File(workspace, "m.txt").apply { writeText("original") }.absolutePath
        val created = File(workspace, "c.txt").absolutePath

        val cpA = manager.createCheckpoint("sessionA", "msgA", "A 的请求", target)
        manager.createCheckpoint("sessionB", "msgB", "B 的请求", target)

        manager.beforeFileModified("sessionA", modified)
        fileAccess.writeFile(modified, "改过了", overwrite = true)
        manager.beforeFileModified("sessionA", created)
        fileAccess.writeFile(created, "新建的", overwrite = true)

        val restored = manager.restoreCodeToCheckpoint("sessionA", cpA.id, target)

        assertEquals(2, restored.restored)
        assertEquals("original", File(modified).readText())
        assertFalse(File(created).exists())
    }

    @Test
    fun restoreSkipsFileChangedAfterSnapshot() = runBlocking {
        // 核心场景：本会话「见过」某版本之后，文件又被别的会话改过；此时回滚不能覆盖对方。
        // 守卫依据的是「本会话最后看到的版本」，所以这里要先让本会话登记一个版本
        // （真实流程里由 readFile / 上一次写入完成登记）。
        val path = File(workspace, "shared.txt").apply { writeText("v1") }.absolutePath
        val cpA = manager.createCheckpoint("sessionA", "msgA", "A 的请求", target)
        manager.beforeFileModified("sessionA", path)
        fileAccess.writeFile(path, "v2-mine", overwrite = true)
        recordSeenVersion("sessionA", path)

        // 快照与登记都完成之后，别人把文件改成 v3
        File(path).writeText("v3-changed-by-other-session")

        val result = manager.restoreCodeToCheckpoint("sessionA", cpA.id, target)

        assertEquals("存在本会话未见过的改动时必须跳过", 0, result.restored)
        assertEquals(1, result.skipped.size)
        assertTrue(
            "跳过清单要能定位到文件，实际=${result.skipped}",
            result.skipped.single().endsWith("shared.txt")
        )
        assertEquals("别人的改动必须保留", "v3-changed-by-other-session", File(path).readText())
    }

    @Test
    fun restoreRevertsOwnChangesEvenWhenTheyDiffer() = runBlocking {
        // 反向保证：本会话自己改过、且这是本会话见过的版本 → 必须照常回滚（这正是回滚的用途）。
        val path = File(workspace, "mine.txt").apply { writeText("v1") }.absolutePath
        val cpA = manager.createCheckpoint("sessionA", "msgA", "A 的请求", target)
        manager.beforeFileModified("sessionA", path)

        // 本会话的编辑流程：登记（readFile）→ 写入 → 再登记
        recordSeenVersion("sessionA", path)
        fileAccess.writeFile(path, "v2-mine", overwrite = true)
        recordSeenVersion("sessionA", path)

        val result = manager.restoreCodeToCheckpoint("sessionA", cpA.id, target)

        assertEquals("本会话自己的改动必须能被撤销", 1, result.restored)
        assertTrue(result.skipped.isEmpty())
        assertEquals("v1", File(path).readText())
    }

    /** 模拟「本会话看到了该文件的当前版本」（等价于 readFile 的登记行为）。 */
    private fun recordSeenVersion(sessionId: String, path: String) {
        val fp = fileAccess.fingerprint(path) ?: return
        versions.record(sessionId, fileAccess.toDisplayPath(path), fp)
    }

    @Test
    fun restoreRecreatesFileDeletedAfterSnapshot() = runBlocking {
        // MODIFY 快照 + 文件在快照后被删除 → 恢复到快照内容。
        // 这是"本会话自己改/删、用户要撤销"的常规场景，必须能回滚回去。
        val path = File(workspace, "vanished.txt").apply { writeText("v1") }.absolutePath
        val cpA = manager.createCheckpoint("sessionA", "msgA", "A 的请求", target)
        manager.beforeFileModified("sessionA", path)

        assertTrue(File(path).delete())

        val result = manager.restoreCodeToCheckpoint("sessionA", cpA.id, target)

        assertEquals(1, result.restored)
        assertTrue(result.skipped.isEmpty())
        assertEquals("应恢复快照内容", "v1", File(path).readText())
    }

    @Test
    fun restoreIsIdempotent() = runBlocking {
        // 连续回滚两次结果一致：第一次已把文件写回快照内容，第二次不应再改出别的东西。
        val path = File(workspace, "same.txt").apply { writeText("v1") }.absolutePath
        val cpA = manager.createCheckpoint("sessionA", "msgA", "A 的请求", target)
        manager.beforeFileModified("sessionA", path)
        fileAccess.writeFile(path, "v2-mine", overwrite = true)

        val first = manager.restoreCodeToCheckpoint("sessionA", cpA.id, target)
        assertEquals(1, first.restored)
        assertEquals("v1", File(path).readText())

        val second = manager.restoreCodeToCheckpoint("sessionA", cpA.id, target)
        assertEquals(1, second.restored)
        assertEquals("v1", File(path).readText())
    }

    @Test
    fun restoreKeepsCreatedFileThatHasNoSessionFingerprint() = runBlocking {
        val path = File(workspace, "created.txt").absolutePath
        val cpA = manager.createCheckpoint("sessionA", "msgA", "A 的请求", target)
        manager.beforeFileModified("sessionA", path)
        fileAccess.writeFile(path, "A 新建的内容", overwrite = true)
        fileAccess.writeFile(path, "后来被其他写入修改", overwrite = true)

        val result = manager.restoreCodeToCheckpoint("sessionA", cpA.id, target)

        assertEquals(0, result.restored)
        assertEquals(listOf(path), result.skipped)
        assertTrue(File(path).exists())
        assertEquals("后来被其他写入修改", File(path).readText())
    }

    @Test
    fun restoreDeletesCreatedFileOnlyWhenCurrentSessionFingerprintMatches() = runBlocking {
        val path = File(workspace, "created-matching.txt").absolutePath
        val checkpoint = manager.createCheckpoint("sessionA", "msgA", "A 的请求", target)
        manager.beforeFileModified("sessionA", path)
        fileAccess.writeFile(path, "A 新建的内容", overwrite = true)
        versions.record("sessionA", path, sha256Fingerprint("A 新建的内容".toByteArray()))

        val result = manager.restoreCodeToCheckpoint("sessionA", checkpoint.id, target)

        assertEquals(1, result.restored)
        assertTrue(result.skipped.isEmpty())
        assertFalse(File(path).exists())
    }

    @Test
    fun restoreKeepsModifyTargetWhenCurrentFingerprintCannotBeRead() = runBlocking {
        val path = File(workspace, "fingerprint-fails.txt").apply { writeText("snapshot") }.absolutePath
        val checkpoint = manager.createCheckpoint("sessionA", "msgA", "A 的请求", target)
        manager.beforeFileModified("sessionA", path)
        fileAccess.writeFile(path, "new content", overwrite = true)
        versions.record("sessionA", path, sha256Fingerprint("new content".toByteArray()))
        fileAccess.failFingerprint = true

        val result = manager.restoreCodeToCheckpoint("sessionA", checkpoint.id, target)

        assertEquals(0, result.restored)
        assertEquals(listOf(path), result.skipped)
        assertEquals("new content", File(path).readText())
    }

    @Test
    fun snapshotsAreScopedToOwningSession() = runBlocking {
        val pathA = File(workspace, "a.txt").apply { writeText("a") }.absolutePath
        val pathB = File(workspace, "b.txt").apply { writeText("b") }.absolutePath

        val cpA = manager.createCheckpoint("sessionA", "msgA", "A 的请求", target)
        val cpB = manager.createCheckpoint("sessionB", "msgB", "B 的请求", target)

        manager.beforeFileModified("sessionA", pathA)
        manager.beforeFileModified("sessionB", pathB)

        assertEquals(listOf(pathA), dao.getFileSnapshotsForCheckpoint(cpA.id).map { it.filePath })
        assertEquals(listOf(pathB), dao.getFileSnapshotsForCheckpoint(cpB.id).map { it.filePath })
    }

    @Test
    fun clearingSessionDropsItsActiveCheckpoint() = runBlocking {
        val path = File(workspace, "a.txt").apply { writeText("original") }.absolutePath
        val cpA = manager.createCheckpoint("sessionA", "msgA", "A 的请求", target)

        manager.clearSessionCheckpoints("sessionA")
        manager.beforeFileModified("sessionA", path)

        assertTrue(dao.getFileSnapshotsForCheckpoint(cpA.id).isEmpty())
    }

    /**
     * 一次修改前的检查点只允许读一遍文件。原实现是 exists + fingerprint + readFile 三次独立访问，
     * 远程 SFTP 下同一个文件被完整传输三遍，而三份结果只能是同一时刻的同一内容。
     */
    @Test
    fun beforeFileModifiedReadsFileOnce() = runBlocking {
        val path = File(workspace, "once.txt").apply { writeText("original") }.absolutePath
        val cp = manager.createCheckpoint("sessionA", "msgA", "A 的请求", target)

        val before = accessCounts()
        manager.beforeFileModified("sessionA", path)
        val delta = accessCounts().zip(before) { after, prev -> after - prev }

        // 顺序：readBytes / readFile / fingerprint / exists
        assertEquals("存在性、原文、指纹必须来自同一次读取", listOf(1, 0, 0, 0), delta)
        assertEquals("MODIFY", dao.getFileSnapshotsForCheckpoint(cp.id).single().changeType)
    }

    /**
     * 文件不存在时是一次失败的读取加一次存在性确认（两个 stat，没有内容传输），仍记为 CREATE。
     */
    @Test
    fun beforeFileModifiedRecordsCreateForMissingFile() = runBlocking {
        val path = File(workspace, "absent.txt").absolutePath
        val cp = manager.createCheckpoint("sessionA", "msgA", "A 的请求", target)

        val before = accessCounts()
        manager.beforeFileModified("sessionA", path)
        val delta = accessCounts().zip(before) { after, prev -> after - prev }

        assertEquals(listOf(1, 0, 0, 1), delta)
        val snapshot = dao.getFileSnapshotsForCheckpoint(cp.id).single()
        assertEquals("CREATE", snapshot.changeType)
        assertNull("新建没有内容版本可言", snapshot.fingerprint)
    }

    /**
     * 快照指纹必须与 [FileAccessProvider.fingerprint] 同口径：回滚守卫比的是
     * 「本会话见过的指纹」与「当前指纹」，口径不一致会让两者永远不等，本会话自己的改动也会被当成外部改动跳过。
     */
    @Test
    fun snapshotFingerprintMatchesFileAccessDigest() = runBlocking {
        val path = File(workspace, "digest.txt").apply { writeText("内容 v1") }.absolutePath
        val cp = manager.createCheckpoint("sessionA", "msgA", "A 的请求", target)

        manager.beforeFileModified("sessionA", path)

        assertEquals(
            fileAccess.fingerprint(path),
            dao.getFileSnapshotsForCheckpoint(cp.id).single().fingerprint
        )
    }

    /**
     * 快照之后由外部（非本会话）做的改动必须仍被识别：这是快照口径从「三次读」换成「一次读」后
     * 最容易碎掉的一条语义。
     */
    @Test
    fun externalChangeAfterSnapshotIsStillRejected() = runBlocking {
        val path = File(workspace, "outside.txt").apply { writeText("v1") }.absolutePath
        val cpA = manager.createCheckpoint("sessionA", "msgA", "A 的请求", target)
        manager.beforeFileModified("sessionA", path)
        recordSeenVersion("sessionA", path) // 本会话读到过 v1

        File(path).writeText("v2-changed-by-other")

        val result = manager.restoreCodeToCheckpoint("sessionA", cpA.id, target)

        assertEquals("外部改动必须保留", 0, result.restored)
        assertEquals(1, result.skipped.size)
        assertEquals("v2-changed-by-other", File(path).readText())
    }

    /**
     * 文件存在但读不出全文（远端超上限、权限不足、目录）：不能记一条空内容的 MODIFY
     * ——回滚会把文件写空；也不能当成新建——回滚会把本就存在的路径删掉。只能跳过并放行写入。
     */
    @Test
    fun unreadableExistingFileSkipsSnapshot() = runBlocking {
        val path = File(workspace, "unreadable.txt").apply { writeText("original") }.absolutePath
        val cp = manager.createCheckpoint("sessionA", "msgA", "A 的请求", target)

        fileAccess.failReadBytes = true
        manager.beforeFileModified("sessionA", path)
        fileAccess.failReadBytes = false

        assertTrue("读不出全文时不能留下快照", dao.getFileSnapshotsForCheckpoint(cp.id).isEmpty())
        assertEquals("更不能用空内容覆盖原文件", "original", File(path).readText())
    }

    private suspend fun checkpointWithFiles(label: String, at: ActiveExecutionTarget): CheckpointEntity {
        val cp = manager.createCheckpoint("chat", label, label, at)
        val modified = File(workspace, "$label-edited").apply { writeText("original") }
        val created = File(workspace, "$label-created")
        manager.beforeFileModified("chat", modified.absolutePath)
        manager.beforeFileModified("chat", created.absolutePath)
        modified.writeText("edited")
        created.writeText("new")
        return cp
    }

    private suspend fun assertBlocked(id: String?, at: ActiveExecutionTarget?, reason: CodeRestoreBlockReason) {
        assertEquals(CodeRestorePreview(null, reason), manager.previewCodeRestore("chat", id, at))
        val failure = try {
            manager.restoreCodeToCheckpoint("chat", id, at)
            null
        } catch (e: CodeRestoreRejected) {
            e.reason
        }
        assertEquals(reason, failure)
        assertEquals(0, fileAccess.writeCalls)
        assertEquals(0, fileAccess.deleteCalls)
    }

    @Test
    fun samePathsOnAnotherBackendCannotRestoreCode() = runBlocking {
        val cp = checkpointWithFiles("a", target)
        val ssh = environment.transition { identity.copy(key = "ssh-B", backend = ExecutionBackend.SSH) }!!
        assertBlocked(cp.id, ssh, CodeRestoreBlockReason.DIFFERENT_TARGET)
    }

    @Test
    fun legacyCheckpointInMiddleRejectsEntireRangeBeforeFirstWrite() = runBlocking {
        val first = checkpointWithFiles("first", target)
        val opening = manager.previewCodeRestore("chat", first.id, target)
        assertEquals(CodeRestorePreview(target, null), opening)
        val old = checkpointWithFiles("old", target)
        dao.insertCheckpoint(old.copy(executionTargetKey = null))
        checkpointWithFiles("last", target)
        assertBlocked(first.id, opening.target, CodeRestoreBlockReason.UNKNOWN_TARGET)
    }

    @Test
    fun returningToFirstWorkspaceDoesNotMakeMixedRangeSafe() = runBlocking {
        val first = checkpointWithFiles("first", target)
        val other = environment.transition { identity.copy(key = "ssh-B", backend = ExecutionBackend.SSH) }!!
        checkpointWithFiles("second", other)
        val back = environment.transition { identity }!!
        checkpointWithFiles("last", back)
        assertBlocked(first.id, back, CodeRestoreBlockReason.MIXED_TARGETS)
    }

    @Test
    fun staleMenuEpochIsRejectedButFreshMatchingPreviewCanRestore() = runBlocking {
        fileAccess.onAccess = { assertTrue("backend access without a target lease", environment.hasWork()) }
        val cp = checkpointWithFiles("files", target)
        val menu = manager.previewCodeRestore("chat", cp.id, target)
        assertEquals(target.identity.key, cp.executionTargetKey)
        assertEquals(CodeRestorePreview(target, null), menu)
        val reconnected = environment.transition { identity }!!
        assertBlocked(cp.id, menu.target, CodeRestoreBlockReason.TARGET_UNAVAILABLE)
        val fresh = manager.previewCodeRestore("chat", cp.id, reconnected)
        assertEquals(CodeRestorePreview(reconnected, null), fresh)
        assertEquals(2, manager.restoreCodeToCheckpoint("chat", cp.id, fresh.target).restored)
        assertEquals(1, fileAccess.writeCalls)
        assertEquals(1, fileAccess.deleteCalls)
    }

    @Test
    fun noTargetDoesNotInventIdentityOrSnapshotAndMissingCheckpointCannotSucceed() = runBlocking {
        val old = checkpointWithFiles("a", target)
        environment.transition { null }
        val unbound = manager.createCheckpoint("chat", "unbound", "unbound", null)
        assertNull(unbound.executionTargetKey)
        val before = accessCounts()
        manager.beforeFileModified("chat", File(workspace, "unbound.txt").absolutePath)
        assertEquals(before, accessCounts())
        assertTrue(dao.getFileSnapshotsForCheckpoint(unbound.id).isEmpty())
        val back = environment.transition { identity }!!
        assertBlocked(old.id, back, CodeRestoreBlockReason.UNKNOWN_TARGET)
        assertBlocked(null, back, CodeRestoreBlockReason.MISSING_CHECKPOINT)
        val sentWithoutTarget = manager.createCheckpoint("chat", "pending", "pending", null)
        assertNull(sentWithoutTarget.executionTargetKey)
    }

    @Test
    fun cancellationDuringFingerprintDoesNotFallThroughToFileWrites() = runBlocking {
        val cp = checkpointWithFiles("a", target)
        fileAccess.onAccess = {
            fileAccess.onAccess = {}
            throw CancellationException("stopped")
        }
        val failure = runCatching { manager.restoreCodeToCheckpoint("chat", cp.id, target) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(0, fileAccess.writeCalls)
        assertEquals(0, fileAccess.deleteCalls)
    }

    @Test
    fun snapshotCannotFollowStaleSendTargetAfterReconnect() = runBlocking {
        val cp = manager.createCheckpoint("chat", "a", "a", target)
        environment.transition { identity }
        val before = accessCounts()
        val failure = runCatching { manager.beforeFileModified("chat", File(workspace, "a").absolutePath) }.exceptionOrNull()
        assertTrue(failure is ExecutionTargetUnavailableException)
        assertEquals(before, accessCounts())
        assertTrue(dao.getFileSnapshotsForCheckpoint(cp.id).isEmpty())
    }

    /** 顺序：readBytes / readFile / fingerprint / exists。 */
    private fun accessCounts(): List<Int> = listOf(
        fileAccess.readBytesCalls,
        fileAccess.readFileCalls,
        fileAccess.fingerprintCalls,
        fileAccess.existsCalls
    )

    private class FakeContext(private val dir: File) : ContextWrapper(null) {
        override fun getFilesDir(): File = dir
    }

    private class FakeCheckpointDao : CheckpointDao {
        private val checkpoints = mutableListOf<CheckpointEntity>()
        private val snapshots = mutableListOf<CheckpointFileSnapshotEntity>()

        override suspend fun insertCheckpoint(checkpoint: CheckpointEntity) {
            checkpoints.removeAll { it.id == checkpoint.id }
            checkpoints += checkpoint
        }

        override suspend fun insertFileSnapshot(snapshot: CheckpointFileSnapshotEntity) {
            snapshots.removeAll { it.id == snapshot.id }
            snapshots += snapshot
        }

        // 同一毫秒创建的 checkpoint 按插入顺序稳定排序，对齐 Room 的 createdAt ASC
        override suspend fun getCheckpointsForSession(sessionId: String): List<CheckpointEntity> =
            checkpoints.filter { it.sessionId == sessionId }.sortedBy { it.createdAt }

        override suspend fun getCheckpointBySessionAndMessage(sessionId: String, messageId: String): CheckpointEntity? =
            checkpoints.firstOrNull { it.sessionId == sessionId && it.userMessageId == messageId }

        override suspend fun getCheckpointById(checkpointId: String): CheckpointEntity? =
            checkpoints.firstOrNull { it.id == checkpointId }

        override suspend fun getFileSnapshotsForCheckpoint(checkpointId: String): List<CheckpointFileSnapshotEntity> =
            snapshots.filter { it.checkpointId == checkpointId }

        override suspend fun countSnapshot(checkpointId: String, filePath: String): Int =
            snapshots.count { it.checkpointId == checkpointId && it.filePath == filePath }

        override suspend fun deleteCheckpointsForSession(sessionId: String) {
            checkpoints.removeAll { it.sessionId == sessionId }
        }

        override suspend fun deleteFileSnapshotsForSession(sessionId: String) {
            val ids = checkpoints.filter { it.sessionId == sessionId }.map { it.id }.toSet()
            snapshots.removeAll { it.checkpointId in ids }
        }

        override suspend fun deleteCheckpointsBefore(cutoffTimestamp: Long) {
            checkpoints.removeAll { it.createdAt < cutoffTimestamp }
        }
    }

    private class LocalFileAccess : FileAccessProvider {
        // 访问次数：用来钉住「一次快照只读一遍文件」这个约定。
        var readBytesCalls = 0
        var readFileCalls = 0
        var fingerprintCalls = 0
        var existsCalls = 0
        var failReadBytes = false
        var failFingerprint = false
        var writeCalls = 0
        var deleteCalls = 0
        var onAccess: () -> Unit = {}

        override fun readFile(path: String): String {
            onAccess()
            readFileCalls++
            return File(path).readText()
        }
        override fun writeFile(path: String, content: String, overwrite: Boolean, encoding: Charset) {
            onAccess()
            writeCalls++
            File(path).parentFile?.mkdirs()
            File(path).writeText(content, encoding)
        }

        override fun exists(path: String): Boolean {
            onAccess()
            existsCalls++
            return File(path).exists()
        }
        override fun delete(path: String) {
            onAccess()
            deleteCalls++
            File(path).delete()
        }

        override fun readLines(path: String): Sequence<String> = throw UnsupportedOperationException()
        override fun isDirectory(path: String): Boolean = throw UnsupportedOperationException()
        override fun isFile(path: String): Boolean = throw UnsupportedOperationException()
        override fun fileSize(path: String): Long = throw UnsupportedOperationException()
        override fun lastModified(path: String): Long = throw UnsupportedOperationException()

        /** 真实实现而非抛异常：checkpoint 回滚前要按指纹判断文件是否已被其他会话改动。 */
        override fun fingerprint(path: String): String? {
            onAccess()
            fingerprintCalls++
            if (failFingerprint) throw java.io.IOException("模拟指纹读取失败")
            val file = File(path)
            if (!file.isFile) return null
            return sha256Fingerprint(file.readBytes())
        }
        override fun permissions(path: String): String = throw UnsupportedOperationException()
        override fun listFiles(path: String): List<FileEntry> = throw UnsupportedOperationException()
        override fun readBytes(path: String): ByteArray {
            onAccess()
            readBytesCalls++
            if (failReadBytes) throw java.io.IOException("模拟读失败")
            val file = File(path)
            if (!file.exists()) throw java.nio.file.NoSuchFileException(path)
            return file.readBytes()
        }
        override fun readBytes(path: String, maxBytes: Long): ByteArray = readBytes(path)
        override fun resolvePath(path: String, followFinalLink: Boolean): String =
            File(path).absolutePath
        override fun writeBytes(path: String, bytes: ByteArray, overwrite: Boolean) {
            File(path).parentFile?.mkdirs()
            File(path).writeBytes(bytes)
        }
        override fun writeStream(path: String, input: InputStream, overwrite: Boolean): Long = throw UnsupportedOperationException()
        override fun listFilesRecursive(path: String, maxDepth: Int): List<String> = emptyList()
        override fun copyToLocal(path: String): File = throw UnsupportedOperationException()
        override fun deleteRecursively(path: String) = throw UnsupportedOperationException()
        override fun rename(path: String, newPath: String) = throw UnsupportedOperationException()
        override fun copy(path: String, newPath: String, overwrite: Boolean) = throw UnsupportedOperationException()
        override fun move(path: String, newPath: String, overwrite: Boolean) = throw UnsupportedOperationException()
        override fun mkdirs(path: String) = throw UnsupportedOperationException()
        override fun parentPath(path: String): String? = throw UnsupportedOperationException()
        override fun toDisplayPath(path: String): String = path
    }
}
