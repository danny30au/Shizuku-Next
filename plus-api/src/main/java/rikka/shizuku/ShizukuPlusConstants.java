package rikka.shizuku;

/**
 * Wire transaction codes and descriptors shared between the Shizuku+ client facade
 * ({@link ShizukuPlusAPI}) and the server-side {@code IShizukuService} dispatcher.
 *
 * <p>Codes 107..130 match the explicit AIDL transaction IDs appended to
 * {@code moe.shizuku.server.IShizukuService} in {@code ShizukuPlus-API}.
 * Codes 10002..10006 match the custom {@code onTransact} codes handled by Shizuku+ servers.
 */
public final class ShizukuPlusConstants {

    private ShizukuPlusConstants() {}

    public static final String BINDER_DESCRIPTOR = "moe.shizuku.server.IShizukuService";

    public static final String PERMISSION_PLUS = "af.shizuku.plus.permission.API_V23";
    public static final String PERMISSION_PLUS_LEGACY = "af.shizuku.manager.permission.API_V23";
    public static final String PERMISSION_ORIGINAL = "moe.shizuku.manager.permission.API_V23";

    // Explicit IShizukuService AIDL transaction codes added by ShizukuPlus-API
    public static final int TRANSACTION_getVirtualMachineManager = 107;
    public static final int TRANSACTION_getStorageProxy = 108;
    public static final int TRANSACTION_getAICorePlus = 109;
    public static final int TRANSACTION_getWindowManagerPlus = 110;
    public static final int TRANSACTION_getContinuityBridge = 111;
    public static final int TRANSACTION_updatePlusFeatureEnabled = 112;
    public static final int TRANSACTION_getOverlayManagerPlus = 113;
    public static final int TRANSACTION_getNetworkGovernorPlus = 114;
    public static final int TRANSACTION_getActivityManagerPlus = 115;
    public static final int TRANSACTION_setPlusSetting = 116;
    public static final int TRANSACTION_elevateApp = 117;
    public static final int TRANSACTION_getRecentLogs = 118;
    public static final int TRANSACTION_getPlusSetting = 119;
    public static final int TRANSACTION_isPlusFeatureEnabled = 120;
    public static final int TRANSACTION_registerAIAutomationBridge = 121;
    public static final int TRANSACTION_getStatusBarGovernorPlus = 122;
    public static final int TRANSACTION_getPackageGovernorPlus = 123;
    public static final int TRANSACTION_getDisplayTunerPlus = 124;
    public static final int TRANSACTION_getAppInspector = 125;
    public static final int TRANSACTION_getPrivilegedDataSource = 126;
    public static final int TRANSACTION_getBackupRestorePlus = 127;
    public static final int TRANSACTION_getApkPatcher = 128;
    public static final int TRANSACTION_getDeviceControlPlus = 129;
    public static final int TRANSACTION_getTaskManagerPlus = 130;

    // Shizuku+ custom onTransact codes
    public static final int BINDER_TRANSACTION_isCustomApiEnabled = 10002;
    public static final int BINDER_TRANSACTION_getDhizukuBinder = 10003;
    public static final int BINDER_TRANSACTION_getServerPatchVersion = 10004;
    public static final int BINDER_TRANSACTION_grantRuntimePermission = 10005;
    public static final int BINDER_TRANSACTION_revokeRuntimePermission = 10006;

    // Interface descriptors for the Plus sub-services
    public static final String DESCRIPTOR_VIRTUAL_MACHINE_MANAGER = "af.shizuku.server.IVirtualMachineManager";
    public static final String DESCRIPTOR_STORAGE_PROXY = "af.shizuku.server.IStorageProxy";
    public static final String DESCRIPTOR_AI_CORE_PLUS = "af.shizuku.server.IAICorePlus";
    public static final String DESCRIPTOR_WINDOW_MANAGER_PLUS = "af.shizuku.server.IWindowManagerPlus";
    public static final String DESCRIPTOR_CONTINUITY_BRIDGE = "af.shizuku.server.IContinuityBridge";
    public static final String DESCRIPTOR_OVERLAY_MANAGER_PLUS = "af.shizuku.server.IOverlayManagerPlus";
    public static final String DESCRIPTOR_NETWORK_GOVERNOR_PLUS = "af.shizuku.server.INetworkGovernorPlus";
    public static final String DESCRIPTOR_ACTIVITY_MANAGER_PLUS = "af.shizuku.server.IActivityManagerPlus";
    public static final String DESCRIPTOR_STATUS_BAR_GOVERNOR_PLUS = "af.shizuku.server.IStatusBarGovernorPlus";
    public static final String DESCRIPTOR_PACKAGE_GOVERNOR_PLUS = "af.shizuku.server.IPackageGovernorPlus";
    public static final String DESCRIPTOR_DISPLAY_TUNER_PLUS = "af.shizuku.server.IDisplayTunerPlus";
    public static final String DESCRIPTOR_APP_INSPECTOR = "af.shizuku.server.IAppInspector";
    public static final String DESCRIPTOR_PRIVILEGED_DATA_SOURCE = "af.shizuku.server.IPrivilegedDataSource";
    public static final String DESCRIPTOR_BACKUP_RESTORE_PLUS = "af.shizuku.server.IBackupRestorePlus";
    public static final String DESCRIPTOR_APK_PATCHER = "af.shizuku.server.IApkPatcher";
    public static final String DESCRIPTOR_DEVICE_CONTROL_PLUS = "af.shizuku.server.IDeviceControlPlus";
    public static final String DESCRIPTOR_TASK_MANAGER_PLUS = "af.shizuku.server.ITaskManagerPlus";

    // Feature toggle keys shared between the manager UI and the server dispatcher
    public static final String FEATURE_CUSTOM_API_ENABLED = "custom_api_enabled";
    public static final String FEATURE_ACTIVITY_MANAGER = "activity_manager";
    public static final String FEATURE_DEVICE_CONTROL = "device_control";
    public static final String FEATURE_DISPLAY_TUNER = "display_tuner";
    public static final String FEATURE_NETWORK_GOVERNOR = "network_governor";
    public static final String FEATURE_OVERLAY_MANAGER = "overlay_manager";
    public static final String FEATURE_PACKAGE_GOVERNOR = "package_governor";
    public static final String FEATURE_STATUS_BAR_GOVERNOR = "status_bar_governor";
    public static final String FEATURE_WINDOW_MANAGER = "window_manager";
    public static final String FEATURE_TASK_MANAGER = "task_manager";
    public static final String FEATURE_STORAGE_PROXY = "storage_proxy";
    public static final String FEATURE_APP_INSPECTOR = "app_inspector";
    public static final String FEATURE_BACKUP_RESTORE = "backup_restore";
    public static final String FEATURE_PRIVILEGED_DATA_SOURCE = "privileged_data_source";
    public static final String FEATURE_AI_CORE = "ai_core";
    public static final String FEATURE_CONTINUITY_BRIDGE = "continuity_bridge";
    public static final String FEATURE_VIRTUAL_MACHINE_MANAGER = "virtual_machine_manager";
    public static final String FEATURE_APK_PATCHER = "apk_patcher";

    public static final String[] ALL_SERVICE_FEATURES = new String[]{
            FEATURE_ACTIVITY_MANAGER,
            FEATURE_DEVICE_CONTROL,
            FEATURE_DISPLAY_TUNER,
            FEATURE_NETWORK_GOVERNOR,
            FEATURE_OVERLAY_MANAGER,
            FEATURE_PACKAGE_GOVERNOR,
            FEATURE_STATUS_BAR_GOVERNOR,
            FEATURE_WINDOW_MANAGER,
            FEATURE_TASK_MANAGER,
            FEATURE_STORAGE_PROXY,
            FEATURE_APP_INSPECTOR,
            FEATURE_BACKUP_RESTORE,
            FEATURE_PRIVILEGED_DATA_SOURCE,
            FEATURE_AI_CORE,
            FEATURE_CONTINUITY_BRIDGE,
            FEATURE_VIRTUAL_MACHINE_MANAGER,
            FEATURE_APK_PATCHER
    };
}
