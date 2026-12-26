package rikka.shizuku.server.util;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.IBinder;
import android.os.ServiceManager;
import android.util.Log;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import rikka.hidden.compat.ActivityManagerApis;
import rikka.hidden.compat.PackageManagerApis;
import rikka.hidden.compat.PermissionManagerApis;
import rikka.shizuku.server.ServerLog;

/**
 * The hidden calls that Android 17 changed, with every signature we know of tried in turn.
 *
 * Android 17 inserted a device id into the permission manager's methods, and the platforms
 * since have not agreed on where: this project passed the permission before the package for
 * `checkPermission` where the fork it was compared against passes the package first, and
 * `revokeRuntimePermission` takes an int device id on one and a string on the other. Guessing
 * one spelling and swallowing the failure is how a permission grant goes missing without a
 * word, which is the worst of the outcomes: the app is told the permission was granted, the
 * platform was never asked, and nothing anywhere says so.
 *
 * So each call is given a list of argument lists, most likely first, and the first that the
 * method accepts is used. A failure that is not a shape mismatch is reported instead of
 * retried, because a platform that refuses a call it understood is answering rather than
 * being asked wrongly. And when nothing matches, the server says so in the log the manager
 * shows, so the grant is not lost silently.
 */
public class Android17Compat {

    private static final String TAG = "ShizukuAndroid17Compat";
    private static final int DEVICE_ID_DEFAULT = 0;

    /** The device id the platform understands as "this device", as a string, and as a name. */
    private static final String DEVICE_ID_DEFAULT_STRING = "default";
    /** What the platform records as the caller of a permission change made from here. */
    private static final String CALLER = "shizuku";

    private static volatile Object sPackageManager;
    private static volatile boolean sPackageManagerFailed;

    private static volatile Object sPermissionManager;
    private static volatile boolean sPermissionManagerFailed;

    private static volatile Object sActivityManager;
    private static volatile boolean sActivityManagerFailed;

    private static volatile boolean sGetPackageInfoFallback;
    private static volatile boolean sGetApplicationInfoFallback;
    private static volatile boolean sGetPackagesForUidFallback;
    private static volatile boolean sCheckPermissionPkgFallback;
    private static volatile boolean sCheckPermissionPidUidFallback;
    private static volatile boolean sCheckPermissionUidFallback;
    private static volatile boolean sGrantPermissionFallback;
    private static volatile boolean sRevokePermissionFallback;

    private static Object packageManager() {
        if (sPackageManager == null && !sPackageManagerFailed) {
            synchronized (Android17Compat.class) {
                if (sPackageManager == null && !sPackageManagerFailed) {
                    try {
                        IBinder binder = ServiceManager.getService("package");
                        Class<?> stub = Class.forName("android.content.pm.IPackageManager$Stub");
                        sPackageManager = stub.getDeclaredMethod("asInterface", IBinder.class)
                                .invoke(null, binder);
                    } catch (Throwable tr) {
                        sPackageManagerFailed = true;
                        Log.w(TAG, "no package manager to fall back on", tr);
                    }
                }
            }
        }
        return sPackageManager;
    }

    private static Object permissionManager() {
        if (sPermissionManager == null && !sPermissionManagerFailed) {
            synchronized (Android17Compat.class) {
                if (sPermissionManager == null && !sPermissionManagerFailed) {
                    try {
                        IBinder binder = ServiceManager.getService("permissionmgr");
                        Class<?> stub = Class.forName("android.permission.IPermissionManager$Stub");
                        sPermissionManager = stub.getDeclaredMethod("asInterface", IBinder.class)
                                .invoke(null, binder);
                    } catch (Throwable tr) {
                        sPermissionManagerFailed = true;
                        Log.w(TAG, "no permission manager to fall back on", tr);
                    }
                }
            }
        }
        return sPermissionManager;
    }

    private static Object activityManager() {
        if (sActivityManager == null && !sActivityManagerFailed) {
            synchronized (Android17Compat.class) {
                if (sActivityManager == null && !sActivityManagerFailed) {
                    try {
                        IBinder binder = ServiceManager.getService("activity");
                        Class<?> stub = Class.forName("android.app.IActivityManager$Stub");
                        sActivityManager = stub.getDeclaredMethod("asInterface", IBinder.class)
                                .invoke(null, binder);
                    } catch (Throwable tr) {
                        sActivityManagerFailed = true;
                        Log.w(TAG, "no activity manager to fall back on", tr);
                    }
                }
            }
        }
        return sActivityManager;
    }

    public static PackageInfo getPackageInfo(String packageName, long flags, int userId) {
        if (!sGetPackageInfoFallback) {
            try {
                return PackageManagerApis.getPackageInfoNoThrow(packageName, flags, userId);
            } catch (NoSuchMethodError e) {
                sGetPackageInfoFallback = true;
            }
        }
        Object pm = packageManager();
        if (pm != null) {
            BinderCompat.Invocation outcome = BinderCompat.invokeFirst(
                    pm,
                    "getPackageInfo",
                    new Object[]{packageName, flags, userId},
                    new Object[]{packageName, flags, DEVICE_ID_DEFAULT, userId},
                    new Object[]{packageName, (int) flags, userId}
            );
            if (outcome.ran) {
                return outcome.result instanceof PackageInfo ? (PackageInfo) outcome.result : null;
            }
            ServerLog.mark("could not read the package info of " + packageName
                    + ": no getPackageInfo signature on this platform accepted it");
        }
        return null;
    }

    public static ApplicationInfo getApplicationInfo(String packageName, long flags, int userId) {
        if (!sGetApplicationInfoFallback) {
            try {
                return PackageManagerApis.getApplicationInfoNoThrow(packageName, flags, userId);
            } catch (NoSuchMethodError e) {
                sGetApplicationInfoFallback = true;
            }
        }
        Object pm = packageManager();
        if (pm != null) {
            BinderCompat.Invocation outcome = BinderCompat.invokeFirst(
                    pm,
                    "getApplicationInfo",
                    new Object[]{packageName, flags, userId},
                    new Object[]{packageName, flags, DEVICE_ID_DEFAULT, userId},
                    new Object[]{packageName, (int) flags, userId}
            );
            if (outcome.ran) {
                return outcome.result instanceof ApplicationInfo ? (ApplicationInfo) outcome.result : null;
            }
            ServerLog.mark("could not read the application info of " + packageName
                    + ": no getApplicationInfo signature on this platform accepted it");
        }
        return null;
    }

    /**
     * Packages belonging to [uid], or null if the lookup itself could not be completed.
     *
     * Returning null on failure (rather than an empty array) preserves the distinction between
     * "the UID has no packages" and "the lookup failed", which callers like `UidPackages` rely on.
     */
    public static String[] getPackagesForUid(int uid) {
        if (!sGetPackagesForUidFallback) {
            try {
                return PackageManagerApis.getPackagesForUid(uid);
            } catch (NoSuchMethodError e) {
                sGetPackagesForUidFallback = true;
            } catch (Throwable tr) {
                Log.w(TAG, "getPackagesForUid failed for uid " + uid, tr);
                return null;
            }
        }
        try {
            Object pm = packageManager();
            if (pm != null) {
                BinderCompat.Invocation outcome = BinderCompat.invokeFirst(
                        pm,
                        "getPackagesForUid",
                        new Object[]{uid},
                        new Object[]{uid, DEVICE_ID_DEFAULT}
                );
                if (outcome.ran) {
                    return outcome.result instanceof String[] ? (String[]) outcome.result : new String[0];
                }
                ServerLog.mark("could not read packages for uid " + uid
                        + ": no getPackagesForUid signature on this platform accepted it");
            }
            return null;
        } catch (Throwable tr) {
            Log.w(TAG, "getPackagesForUid failed for uid " + uid, tr);
            return null;
        }
    }

    /** Non-null list form of [getPackagesForUid] for callers that iterate directly. */
    public static List<String> getPackagesForUidNoThrow(int uid) {
        String[] packages = getPackagesForUid(uid);
        if (packages == null || packages.length == 0) {
            return Collections.emptyList();
        }
        return Arrays.asList(packages);
    }

    /**
     * Whether [packageName] holds [permissionName].
     *
     * Both orders of the first two arguments are tried, because the two do not read the same
     * and getting it wrong answers "denied" for a permission that is held, which looks like a
     * permission problem rather than a programming one.
     */
    public static int checkPermission(String permissionName, String packageName, int userId) {
        if (!sCheckPermissionPkgFallback) {
            try {
                return PermissionManagerApis.checkPermission(permissionName, packageName, userId);
            } catch (NoSuchMethodError e) {
                sCheckPermissionPkgFallback = true;
            } catch (Throwable tr) {
                Log.w(TAG, "checkPermission failed", tr);
                return android.content.pm.PackageManager.PERMISSION_DENIED;
            }
        }
        try {
            Object pm = permissionManager();
            if (pm == null) return android.content.pm.PackageManager.PERMISSION_DENIED;

            BinderCompat.Invocation outcome = BinderCompat.invokeFirst(
                    pm,
                    "checkPermission",
                    new Object[]{permissionName, packageName, userId},
                    new Object[]{packageName, permissionName, userId},
                    new Object[]{permissionName, packageName, DEVICE_ID_DEFAULT, userId},
                    new Object[]{packageName, permissionName, DEVICE_ID_DEFAULT, userId},
                    new Object[]{permissionName, packageName, DEVICE_ID_DEFAULT_STRING, userId},
                    new Object[]{packageName, permissionName, DEVICE_ID_DEFAULT_STRING, userId}
            );
            if (outcome.ran && outcome.result instanceof Integer) {
                return (Integer) outcome.result;
            }
            return android.content.pm.PackageManager.PERMISSION_DENIED;
        } catch (Throwable tr) {
            Log.w(TAG, "checkPermission failed", tr);
            return android.content.pm.PackageManager.PERMISSION_DENIED;
        }
    }

    /** Whether the process ([pid], [uid]) holds [permissionName], with IActivityManager & UID fallback. */
    public static int checkPermission(String permissionName, int pid, int uid) {
        if (!sCheckPermissionPidUidFallback) {
            try {
                return ActivityManagerApis.checkPermission(permissionName, pid, uid);
            } catch (NoSuchMethodError e) {
                sCheckPermissionPidUidFallback = true;
            } catch (Throwable tr) {
                Log.w(TAG, "checkPermission for pid/uid failed", tr);
                return android.content.pm.PackageManager.PERMISSION_DENIED;
            }
        }
        try {
            Object am = activityManager();
            if (am != null) {
                BinderCompat.Invocation outcome = BinderCompat.invokeFirst(
                        am,
                        "checkPermission",
                        new Object[]{permissionName, pid, uid},
                        new Object[]{permissionName, pid, uid, DEVICE_ID_DEFAULT}
                );
                if (outcome.ran && outcome.result instanceof Integer) {
                    return (Integer) outcome.result;
                }
            }
            return checkPermission(permissionName, uid);
        } catch (Throwable tr) {
            Log.w(TAG, "checkPermission for pid/uid failed", tr);
            return android.content.pm.PackageManager.PERMISSION_DENIED;
        }
    }

    /** Whether the process with [uid] holds [permissionName]. */
    public static int checkPermission(String permissionName, int uid) {
        if (!sCheckPermissionUidFallback) {
            try {
                return PermissionManagerApis.checkPermission(permissionName, uid);
            } catch (NoSuchMethodError e) {
                sCheckPermissionUidFallback = true;
            } catch (Throwable tr) {
                Log.w(TAG, "checkPermission for a uid failed", tr);
                return android.content.pm.PackageManager.PERMISSION_DENIED;
            }
        }
        try {
            Object pm = permissionManager();
            if (pm != null) {
                // The permission manager spells this one checkPermission(permission, deviceId, uid)
                // and the package manager spells it checkUidPermission(uid, permission); both are
                // tried because the one that exists is the one that answers.
                BinderCompat.Invocation outcome = BinderCompat.invokeFirst(
                        pm,
                        "checkPermission",
                        new Object[]{permissionName, DEVICE_ID_DEFAULT, uid},
                        new Object[]{permissionName, DEVICE_ID_DEFAULT_STRING, uid},
                        new Object[]{permissionName, uid}
                );
                if (outcome.ran && outcome.result instanceof Integer) {
                    return (Integer) outcome.result;
                }
            }

            Object npm = packageManager();
            if (npm != null) {
                BinderCompat.Invocation outcome = BinderCompat.invokeFirst(
                        npm,
                        "checkUidPermission",
                        new Object[]{uid, permissionName},
                        new Object[]{permissionName, uid}
                );
                if (outcome.ran && outcome.result instanceof Integer) {
                    return (Integer) outcome.result;
                }
            }
            return android.content.pm.PackageManager.PERMISSION_DENIED;
        } catch (Throwable tr) {
            Log.w(TAG, "checkPermission for a uid failed", tr);
            return android.content.pm.PackageManager.PERMISSION_DENIED;
        }
    }

    /** Grants a runtime permission, and says whether the platform was reached. */
    public static boolean grantRuntimePermission(String packageName, String permissionName,
                                                 int userId) {
        if (!sGrantPermissionFallback) {
            try {
                PermissionManagerApis.grantRuntimePermission(packageName, permissionName, userId);
                return true;
            } catch (NoSuchMethodError e) {
                sGrantPermissionFallback = true;
            } catch (Throwable tr) {
                Log.w(TAG, "grantRuntimePermission failed", tr);
                return false;
            }
        }
        try {
            Object pm = permissionManager();
            if (pm == null) return false;

            if (BinderCompat.invokeFirst(
                    pm,
                    "grantRuntimePermission",
                    new Object[]{packageName, permissionName, DEVICE_ID_DEFAULT, userId},
                    new Object[]{packageName, permissionName, DEVICE_ID_DEFAULT_STRING, userId},
                    new Object[]{packageName, permissionName, userId},
                    new Object[]{packageName, permissionName, DEVICE_ID_DEFAULT, userId, CALLER},
                    new Object[]{packageName, permissionName, DEVICE_ID_DEFAULT_STRING, userId, CALLER}
            ).ran) {
                return true;
            }

            ServerLog.mark("could not grant " + permissionName + " to " + packageName
                    + ": no grantRuntimePermission signature on this platform accepted it");
            return false;
        } catch (Throwable tr) {
            Log.w(TAG, "grantRuntimePermission failed", tr);
            return false;
        }
    }

    /** Revokes a runtime permission, and says whether the platform was reached. */
    public static boolean revokeRuntimePermission(String packageName, String permissionName,
                                                  int userId) {
        if (!sRevokePermissionFallback) {
            try {
                PermissionManagerApis.revokeRuntimePermission(packageName, permissionName, userId);
                return true;
            } catch (NoSuchMethodError e) {
                sRevokePermissionFallback = true;
            } catch (Throwable tr) {
                Log.w(TAG, "revokeRuntimePermission failed", tr);
                return false;
            }
        }
        try {
            Object pm = permissionManager();
            if (pm == null) return false;

            if (BinderCompat.invokeFirst(
                    pm,
                    "revokeRuntimePermission",
                    new Object[]{packageName, permissionName, DEVICE_ID_DEFAULT, userId, CALLER},
                    new Object[]{packageName, permissionName, DEVICE_ID_DEFAULT_STRING, userId, CALLER},
                    new Object[]{packageName, permissionName, DEVICE_ID_DEFAULT, userId},
                    new Object[]{packageName, permissionName, DEVICE_ID_DEFAULT_STRING, userId},
                    new Object[]{packageName, permissionName, userId}
            ).ran) {
                return true;
            }

            ServerLog.mark("could not revoke " + permissionName + " from " + packageName
                    + ": no revokeRuntimePermission signature on this platform accepted it");
            return false;
        } catch (Throwable tr) {
            Log.w(TAG, "revokeRuntimePermission failed", tr);
            return false;
        }
    }
}
