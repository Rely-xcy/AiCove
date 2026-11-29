package com.aicove.feature.plugin.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginRootApprovalPolicyTest {

    @Test
    fun rootApprovalsCannotBeResolvedByPlugin() {
        assertFalse(PluginRootApprovalPolicy.canPluginResolve("Root"))
    }

    @Test
    fun ordinaryToolApprovalsRemainPluginResolvable() {
        assertTrue(PluginRootApprovalPolicy.canPluginResolve("Bash"))
    }
}
