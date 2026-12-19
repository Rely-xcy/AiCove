package com.aicove.core.branding

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HostDataLayoutTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun movesHostPrivateFilesIntoCategoryDirs() {
        val host = temporary.newFolder("aicove")
        File(host, "permissions.json").writeText("rules")
        File(host, "provision.log").writeText("boot")

        val moved = HostDataLayout.migrateOnce(host)

        assertEquals(2, moved)
        assertEquals("rules", File(host, "config/permissions.json").readText())
        assertEquals("boot", File(host, "logs/provision.log").readText())
        assertFalse(File(host, "permissions.json").exists())
        assertFalse(File(host, "provision.log").exists())
    }

    @Test
    fun keepsBothCopiesWhenTargetAlreadyExists() {
        val host = temporary.newFolder("aicove")
        File(host, "permissions.json").writeText("legacy")
        File(host, "config").mkdirs()
        File(host, "config/permissions.json").writeText("current")

        val moved = HostDataLayout.migrateOnce(host)

        assertEquals(0, moved)
        // 旧文件保留原处，新位置不被覆盖
        assertEquals("legacy", File(host, "permissions.json").readText())
        assertEquals("current", File(host, "config/permissions.json").readText())
    }

    @Test
    fun archivesLegacyMigrationDirectories() {
        val base = temporary.newFolder("files")
        val host = File(base, "aicove").apply { mkdirs() }
        val legacy = File(base, ".aicove-legacy-abc").apply { mkdirs() }
        File(legacy, "settings").writeText("v1")

        val moved = HostDataLayout.migrateOnce(host)

        assertEquals(1, moved)
        assertEquals("v1", File(host, "archive/.aicove-legacy-abc/settings").readText())
        assertFalse(legacy.exists())
    }

    @Test
    fun configFileCreatesCategoryDirectory() {
        val host = temporary.newFolder("aicove")
        val file = HostDataLayout.configFile(host, "permissions.json")
        assertTrue(file.parentFile!!.isDirectory)
        assertEquals(HostDataLayout.CONFIG_DIR, file.parentFile!!.name)
    }

    @Test
    fun layoutMigrationRunsOnlyOnce() {
        val host = temporary.newFolder("aicove")
        File(host, "permissions.json").writeText("rules")
        assertEquals(1, HostDataLayout.migrateOnce(host))
        // 整理过一次后，旧位置再出现文件也不再搬：这是布局迁移，不该长期挂在启动路径上。
        File(host, "provision.log").writeText("boot")
        assertEquals(0, HostDataLayout.migrateOnce(host))
        assertTrue(File(host, "provision.log").isFile)
        assertTrue(File(host, ".layout-v1").isFile)
    }

    @Test
    fun secondRunIsNoOp() {
        val host = temporary.newFolder("aicove")
        File(host, "permissions.json").writeText("rules")
        assertEquals(1, HostDataLayout.migrateOnce(host))
        assertEquals(0, HostDataLayout.migrateOnce(host))
    }
}