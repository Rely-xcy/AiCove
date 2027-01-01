package com.aicove.core.branding

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BrandPathsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun bothContainerPathsBindTheSameMigratedRoot() {
        val filesDir = temporary.root
        val old = File(filesDir, "aicode").apply { mkdir() }
        File(old, "fixture.txt").writeText("fixture")
        val selected = BrandPaths.hostDirectory(filesDir)
        assertEquals(File(filesDir, "aicove").canonicalFile, selected.canonicalFile)
        assertEquals("fixture", File(selected, "fixture.txt").readText())
        assertEquals(selected, BrandPaths.hostDirectory(filesDir))
        assertEquals(listOf("${selected.absolutePath}:/root/.aicove", "${selected.absolutePath}:/root/.aicode"),
            BrandPaths.containerBindings(selected))
    }

    @Test
    fun legacyAliasIsRemovedAfterHostMigration() {
        val filesDir = temporary.root
        val legacy = File(filesDir, "aicode").apply { mkdir() }
        File(legacy, "fixture.txt").writeText("fixture")
        val selected = BrandPaths.hostDirectory(filesDir)
        // 内容已并进新目录
        assertEquals("fixture", File(selected, "fixture.txt").readText())
        // 兼容软链接已被清掉，且再次调用不会装回来
        val legacyPath = File(filesDir, "aicode").toPath()
        assertFalse(Files.exists(legacyPath, LinkOption.NOFOLLOW_LINKS))
        assertEquals(selected, BrandPaths.hostDirectory(filesDir))
        assertFalse(Files.exists(legacyPath, LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun legacyAliasIsRemovedAfterProjectMigration() {
        val workspace = temporary.newFolder("ws")
        val legacy = File(workspace, ".aicode").apply { mkdir() }
        File(legacy, "tools.json").writeText("{}")
        val selected = BrandPaths.projectDirectory(workspace.path)
        assertEquals("{}", File(selected, "tools.json").readText())
        val legacyPath = File(workspace, ".aicode").toPath()
        assertFalse(Files.exists(legacyPath, LinkOption.NOFOLLOW_LINKS))
        assertEquals(selected, BrandPaths.projectDirectory(workspace.path))
        assertFalse(Files.exists(legacyPath, LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun containerAliasesMatchWholePathSegmentsOnly() {
        assertEquals("", BrandPaths.containerConfigRelativePath("/root/.aicove"))
        assertEquals("", BrandPaths.containerConfigRelativePath("/root/.aicode/"))
        assertEquals("docs/index.md", BrandPaths.containerConfigRelativePath("/root/.aicove/docs/index.md"))
        assertEquals("docs/index.md", BrandPaths.containerConfigRelativePath("/root/.aicode/docs/index.md"))
        assertNull(BrandPaths.containerConfigRelativePath("/root/.aicode-other/docs"))
        assertNull(BrandPaths.containerConfigRelativePath("/tmp/.aicove/docs"))
    }

    @Test
    fun hostConfigRootCannotBeRedirectedToAnotherDirectory() {
        val filesDir = temporary.newFolder("files")
        val unrelated = temporary.newFolder("unrelated")
        val marker = File(unrelated, "fixture.txt").apply { writeText("unchanged") }
        Files.createSymbolicLink(File(filesDir, "aicode").toPath(), unrelated.toPath())

        assertThrows(IOException::class.java) { BrandPaths.prepareHostDirectory(filesDir) }
        assertEquals("unchanged", marker.readText())
    }

    @Test
    fun primaryBrandAndLegacyProtocolHaveDistinctPrefixes() {
        assertEquals("AICOVE_", BrandPaths.ENV_PREFIX)
        assertEquals("AICODE_", BrandPaths.Legacy.ENV_PREFIX)
        assertEquals("aicode", BrandPaths.ASSETS_DIR_NAME)
    }

    @Test
    fun directoryMigrationHasDistinctNewAndLegacyRoots() {
        assertEquals("/root/.aicove", BrandPaths.CONFIG_ROOT)
        assertEquals(".aicove", BrandPaths.CONFIG_DIR_NAME)
        assertEquals("aicove", BrandPaths.HOST_DIR_NAME)
        assertEquals("/root/.aicode", BrandPaths.Legacy.CONFIG_ROOT)
        assertEquals(".aicode", BrandPaths.Legacy.CONFIG_DIR_NAME)
        assertEquals("aicode", BrandPaths.Legacy.HOST_DIR_NAME)
    }
}
