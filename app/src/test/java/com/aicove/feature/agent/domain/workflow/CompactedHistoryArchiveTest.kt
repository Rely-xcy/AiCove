package com.aicove.feature.agent.domain.workflow

import com.aicove.feature.agent.domain.container.ContainerInstaller
import com.aicove.feature.agent.domain.model.AgentMessage
import io.mockk.every
import io.mockk.mockk
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CompactedHistoryArchiveTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun archiveWritesRawTextAndReturnsContainerPath() {
        val dir = temp.newFolder("aicove")
        val installer = mockk<ContainerInstaller>()
        every { installer.aicodeDir } returns dir
        val archive = FileCompactedHistoryArchive(installer)

        val path = archive.archive(
            "s-1",
            listOf(
                AgentMessage.UserMessage(content = "原始提问"),
                AgentMessage.ToolResultMessage(toolName = "read_file", result = "文件内容")
            )
        )

        assertNotNull(path)
        assertTrue(path!!.startsWith(COMPACTED_HISTORY_CONTAINER_DIR + "/"))
        val file = File(dir, COMPACTED_HISTORY_DIR_NAME + "/" + path.substringAfterLast('/'))
        assertTrue(file.isFile)
        val text = file.readText()
        assertTrue(text.contains("原始提问"))
        assertTrue(text.contains("文件内容"))
    }

    @Test
    fun emptyHistoryWritesNothing() {
        val dir = temp.newFolder("aicove")
        val installer = mockk<ContainerInstaller>()
        every { installer.aicodeDir } returns dir
        val archive = FileCompactedHistoryArchive(installer)

        assertNull(archive.archive("s-1", emptyList()))
        assertTrue(File(dir, COMPACTED_HISTORY_DIR_NAME).listFiles().isNullOrEmpty())
    }

    @Test
    fun referencedFileNamesAreParsedFromSummaryText() {
        val path = "$COMPACTED_HISTORY_CONTAINER_DIR/s-1-20260101-010203.md"
        val summaries = listOf(
            "结论……\n\n（被折叠的历史原文已存档：$path ，需要核对更早的细节时可读取该文件。）",
            "没有路径的摘要"
        )

        assertEquals(setOf("s-1-20260101-010203.md"), referencedArchiveFileNames(summaries))
    }
}