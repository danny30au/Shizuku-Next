package moe.shizuku.manager.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import rikka.shizuku.ShizukuPlusConstants
import rikka.shizuku.server.ServerConstants

/**
 * Guards the Shizuku+ wire protocol and multi-permission invariants that cannot drift without
 * silently breaking either stock Shizuku or Shizuku+ clients.
 */
class ShizukuPlusConstantsTest {

    @Test
    fun `all Shizuku and ShizukuPlus API permissions are recognized`() {
        assertTrue(ServerConstants.isApiPermission("moe.shizuku.manager.permission.API_V23"))
        assertTrue(ServerConstants.isApiPermission("af.shizuku.plus.permission.API_V23"))
        assertTrue(ServerConstants.isApiPermission("af.shizuku.manager.permission.API_V23"))

        assertFalse(ServerConstants.isApiPermission(null))
        assertFalse(ServerConstants.isApiPermission(""))
        assertFalse(ServerConstants.isApiPermission("android.permission.CAMERA"))
    }

    @Test
    fun `hasApiPermission detects any supported permission in requestedPermissions`() {
        assertFalse(ServerConstants.hasApiPermission(null))
        assertFalse(ServerConstants.hasApiPermission(emptyArray()))
        assertFalse(ServerConstants.hasApiPermission(arrayOf("android.permission.INTERNET")))

        assertTrue(ServerConstants.hasApiPermission(arrayOf("moe.shizuku.manager.permission.API_V23")))
        assertTrue(
            ServerConstants.hasApiPermission(
                arrayOf("android.permission.INTERNET", "af.shizuku.plus.permission.API_V23")
            )
        )
        assertTrue(ServerConstants.hasApiPermission(arrayOf("af.shizuku.manager.permission.API_V23")))
    }

    @Test
    fun `custom transaction codes do not collide between ShizukuNext and ShizukuPlus`() {
        val codes = listOf(
            ServerConstants.BINDER_TRANSACTION_getApplications,
            ServerConstants.BINDER_TRANSACTION_getClientProcesses,
            ServerConstants.BINDER_TRANSACTION_stopClientProcess,
            ShizukuPlusConstants.BINDER_TRANSACTION_isCustomApiEnabled,
            ShizukuPlusConstants.BINDER_TRANSACTION_getDhizukuBinder,
            ShizukuPlusConstants.BINDER_TRANSACTION_getServerPatchVersion,
            ShizukuPlusConstants.BINDER_TRANSACTION_grantRuntimePermission,
            ShizukuPlusConstants.BINDER_TRANSACTION_revokeRuntimePermission,
            ShizukuPlusConstants.TRANSACTION_getVirtualMachineManager,
            ShizukuPlusConstants.TRANSACTION_getStorageProxy,
            ShizukuPlusConstants.TRANSACTION_getAICorePlus,
            ShizukuPlusConstants.TRANSACTION_getWindowManagerPlus,
            ShizukuPlusConstants.TRANSACTION_getContinuityBridge,
            ShizukuPlusConstants.TRANSACTION_updatePlusFeatureEnabled,
            ShizukuPlusConstants.TRANSACTION_getOverlayManagerPlus,
            ShizukuPlusConstants.TRANSACTION_getNetworkGovernorPlus,
            ShizukuPlusConstants.TRANSACTION_getActivityManagerPlus,
            ShizukuPlusConstants.TRANSACTION_setPlusSetting,
            ShizukuPlusConstants.TRANSACTION_elevateApp,
            ShizukuPlusConstants.TRANSACTION_getRecentLogs,
            ShizukuPlusConstants.TRANSACTION_getPlusSetting,
            ShizukuPlusConstants.TRANSACTION_isPlusFeatureEnabled,
            ShizukuPlusConstants.TRANSACTION_registerAIAutomationBridge,
            ShizukuPlusConstants.TRANSACTION_getStatusBarGovernorPlus,
            ShizukuPlusConstants.TRANSACTION_getPackageGovernorPlus,
            ShizukuPlusConstants.TRANSACTION_getDisplayTunerPlus,
            ShizukuPlusConstants.TRANSACTION_getAppInspector,
            ShizukuPlusConstants.TRANSACTION_getPrivilegedDataSource,
            ShizukuPlusConstants.TRANSACTION_getBackupRestorePlus,
            ShizukuPlusConstants.TRANSACTION_getApkPatcher,
            ShizukuPlusConstants.TRANSACTION_getDeviceControlPlus,
            ShizukuPlusConstants.TRANSACTION_getTaskManagerPlus,
        )

        assertEquals(codes.size, codes.toSet().size)
        assertEquals(10002, ShizukuPlusConstants.BINDER_TRANSACTION_isCustomApiEnabled)
        assertEquals(10003, ShizukuPlusConstants.BINDER_TRANSACTION_getDhizukuBinder)
        assertEquals(107, ShizukuPlusConstants.TRANSACTION_getVirtualMachineManager)
        assertEquals(130, ShizukuPlusConstants.TRANSACTION_getTaskManagerPlus)
    }

    @Test
    fun `UI service controls match every ShizukuPlus server feature key`() {
        val uiKeys = moe.shizuku.manager.plus.ShizukuPlusControl.services.map { it.key }
        val serverKeys = ShizukuPlusConstants.ALL_SERVICE_FEATURES.toList()

        assertEquals(17, serverKeys.size)
        assertEquals(serverKeys.size, serverKeys.toSet().size)
        assertEquals(serverKeys.toSet(), uiKeys.toSet())
        assertEquals(uiKeys.size, uiKeys.toSet().size)
    }
}
