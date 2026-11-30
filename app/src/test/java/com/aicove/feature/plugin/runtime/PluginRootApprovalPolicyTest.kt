package com.aicove.feature.plugin.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginRootApprovalPolicyTest {

    @Test
    fun privilegedApprovalsCannotBeResolvedByPlugin() {
        assertTrue(PluginRootApprovalPolicy.requiresHostApproval("Root"))
        assertTrue(PluginRootApprovalPolicy.requiresHostApproval("vscreen_start"))
        assertFalse(PluginRootApprovalPolicy.canPluginResolve("Root"))
        assertFalse(PluginRootApprovalPolicy.canPluginResolve("vscreen_start"))
    }

    @Test
    fun ordinaryToolApprovalsRemainPluginResolvable() {
        assertFalse(PluginRootApprovalPolicy.requiresHostApproval("Bash"))
        assertTrue(PluginRootApprovalPolicy.canPluginResolve("Bash"))
    }
}
