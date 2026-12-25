package rikka.shizuku.server;

import rikka.shizuku.ShizukuPlusConstants;

public class ServerConstants {

    public static final int MANAGER_APP_NOT_FOUND = 50;

    public static final String PERMISSION = ShizukuPlusConstants.PERMISSION_ORIGINAL;
    public static final String PERMISSION_PLUS = ShizukuPlusConstants.PERMISSION_PLUS;
    public static final String PERMISSION_PLUS_LEGACY = ShizukuPlusConstants.PERMISSION_PLUS_LEGACY;

    public static final String[] API_PERMISSIONS = new String[]{
            PERMISSION,
            PERMISSION_PLUS,
            PERMISSION_PLUS_LEGACY
    };

    /**
     * True for any spelling of the Shizuku or Shizuku+ API permission. Holding it authorises a
     * client, so client-facing permission grant/revoke APIs must never grant or revoke it.
     */
    public static boolean isApiPermission(String permission) {
        return PERMISSION.equals(permission)
                || PERMISSION_PLUS.equals(permission)
                || PERMISSION_PLUS_LEGACY.equals(permission);
    }

    /** True when [requestedPermissions] declares any Shizuku or Shizuku+ API permission. */
    public static boolean hasApiPermission(String[] requestedPermissions) {
        if (requestedPermissions == null) return false;
        for (String perm : requestedPermissions) {
            if (isApiPermission(perm)) return true;
        }
        return false;
    }

    /**
     * The action the manager's permission prompt answers, as [managerPackage] is installed.
     *
     * This used to be built from the package the manager was *built* with, which is the same
     * string only while the app runs under its original name. Stealth mode renames the package,
     * and the manifest rewrite covers the activity's action along with everything else - so a
     * hidden copy declares its own name + ".intent.action.REQUEST_PERMISSION" while the server
     * went on asking for the original spelling. The intent named a package that is installed and
     * an action nothing there answers, which is a request that reaches nobody: the app asking for
     * permission is left waiting with no prompt to answer it.
     *
     * The server knows the manager's package as it is now - it reads it off the APK it was started
     * from, see [ShizukuService.MANAGER_APPLICATION_ID] - so the request is built from that rather
     * than from moe.shizuku.server.BuildConfig.MANAGER_APPLICATION_ID.
     */
    public static String requestPermissionAction(String managerPackage) {
        return managerPackage + ".intent.action.REQUEST_PERMISSION";
    }

    public static final int BINDER_TRANSACTION_getApplications = 10001;
    // Shizuku+ wire protocol occupies 10002..10006 (see ShizukuPlusConstants); keep Shizuku-Next's
    // manager-only process inspection transactions in a disjoint range.
    public static final int BINDER_TRANSACTION_getClientProcesses = 10102;
    public static final int BINDER_TRANSACTION_stopClientProcess = 10103;

    public static final String KEY_CLIENT_PROCESS_UID = "client_process_uid";
    public static final String KEY_CLIENT_PROCESS_PID = "client_process_pid";
    public static final String KEY_CLIENT_PROCESS_PACKAGE = "client_process_package";
    public static final String KEY_CLIENT_PROCESS_API_VERSION = "client_process_api_version";
    public static final String KEY_CLIENT_PROCESS_ALLOWED = "client_process_allowed";
}
