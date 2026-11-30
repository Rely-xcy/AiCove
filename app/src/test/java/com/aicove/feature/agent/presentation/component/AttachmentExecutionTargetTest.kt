package com.aicove.feature.agent.presentation.component

import com.aicove.core.lifecycle.ActiveExecutionTarget
import com.aicove.core.lifecycle.ExecutionBackend
import com.aicove.core.lifecycle.ExecutionTargetIdentity
import com.aicove.core.ui.ImageSource
import com.aicove.feature.agent.presentation.AgentAttachment
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test

class AttachmentExecutionTargetTest {
    @Test
    fun existingLocalCopyRemainsUsableWithoutRemoteLookup() = runBlocking {
        val local = File.createTempFile("attachment-local", ".txt").apply { writeText("original copy") }
        try {
            assertEquals(LocalFileResolution.Found(local), resolveLocalFile(attachment(local.absolutePath, "target-a")))
        } finally {
            local.delete()
        }
    }

    @Test
    fun missingLocalCopyIsNeverReFetchedFromWorkspacePath() = runBlocking {
        assertEquals(LocalFileResolution.Missing, resolveLocalFile(attachment("/missing/old-copy", "target-a")))
        assertEquals(LocalFileResolution.Missing, resolveLocalFile(attachment("/missing/legacy-copy", null)))
    }

    @Test
    fun imageViewerUsesOnlyLocalCopyForSentAttachments() {
        val request = attachment("/missing/old-copy", "target-a").copy(isImage = true).toViewerRequest()
        assertTrue(request.sources.isNotEmpty())
        assertTrue(request.sources.all { it is com.aicove.core.ui.ImageSource.LocalFile })
    }

    @Test
    fun markdownImagesWithoutPersistedSourceIdentityFailClosed() {
        assertFalse(isMarkdownContainerImageAllowed())
        assertTrue(markdownViewerRequest("/workspace/a/image.png").sources.isEmpty())
    }

    @Test
    fun chatImageLoaderRejectsContainerPathsWithoutTargetIdentity() = runBlocking {
        var fetchCount = 0
        val load = chatImageLoader(100, 10_000L, copyToLocal = { _, _ ->
            fetchCount++
            File("/tmp/should-not-copy")
        })

        assertEquals(null, load(ImageSource.ContainerPath("/workspace/old/image.png")))
        assertEquals(0, fetchCount)
    }

    @Test
    fun imageFromOldTargetIsNotFetchedFromCurrentWorkspace() = runBlocking {
        var fetchCount = 0
        val target = ActiveExecutionTarget(
            ExecutionTargetIdentity("local:/workspace-b", "/workspace-b", ExecutionBackend.LOCAL),
            epoch = 2L
        )
        val source = ImageSource.ContainerPath("/workspace-b/image.png", expectedTargetKey = "local:/workspace-a")

        val result = copyTargetBoundImageSource(source, target) { _, _ ->
            fetchCount++
            File("/tmp/should-not-copy")
        }

        assertEquals(null, result)
        assertEquals(0, fetchCount)
    }

    @Test
    fun imageFromSameTargetUsesItsBoundWorkspace() = runBlocking {
        var copiedPath: String? = null
        val target = ActiveExecutionTarget(
            ExecutionTargetIdentity("local:/workspace-a", "/workspace-a", ExecutionBackend.LOCAL),
            epoch = 1L
        )
        val source = ImageSource.ContainerPath("/workspace-a/image.png", expectedTargetKey = "local:/workspace-a")

        copyTargetBoundImageSource(source, target) { _, path ->
            copiedPath = path
            File("/tmp/image.png")
        }

        assertEquals("/workspace-a/image.png", copiedPath)
    }

    @Test
    fun ownerKeysSeparateSessionsAndTargetsAndUploadedIdentitySurvivesPersistenceMapping() {
        val first = AttachmentOwnerKey("session-a", "target-a")
        assertFalse(first == AttachmentOwnerKey("session-b", "target-a"))
        assertFalse(first == AttachmentOwnerKey("session-a", "target-b"))

        val pending = UploadedWorkspaceFile(
            fileName = "file.txt",
            containerPath = "/workspace/a/file.txt",
            localPath = "/tmp/file.txt",
            mimeType = "text/plain",
            sizeBytes = 1L
        ).toPendingAttachment("target-a")
        assertEquals("target-a", listOf(pending).toAgentAttachments().single().executionTargetKey)
    }

    private fun attachment(localPath: String, targetKey: String?) = AgentAttachment(
        fileName = "file.txt",
        containerPath = "/workspace/a/file.txt",
        localPath = localPath,
        mimeType = "text/plain",
        sizeBytes = 1L,
        isImage = false,
        executionTargetKey = targetKey
    )
}
