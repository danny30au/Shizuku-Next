package rikka.shizuku.server;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.util.ArrayMap;

import java.io.File;
import java.util.Collections;
import java.util.Map;

import moe.shizuku.starter.ServiceStarter;
import rikka.shizuku.server.util.Android17Compat;
import rikka.shizuku.server.util.UsersCompat;

public class ShizukuUserServiceManager extends UserServiceManager {

    private final Map<UserServiceRecord, ApkChangedListener> apkChangedListeners =
            Collections.synchronizedMap(new ArrayMap<>());

    private static final boolean HAS_APP_PROCESS_32 = new File("/system/bin/app_process32").exists();

    public ShizukuUserServiceManager() {
        super();
    }

    @Override
    public String getUserServiceStartCmd(
            UserServiceRecord record, String key, String token, String packageName,
            String classname, String processNameSuffix, int callingUid, boolean use32Bits, boolean debug) {

        String appProcess = "/system/bin/app_process";
        if (use32Bits && HAS_APP_PROCESS_32) {
            appProcess = "/system/bin/app_process32";
        }
        ApplicationInfo managerInfo = ShizukuService.getManagerApplicationInfoCached();
        if (managerInfo == null || managerInfo.sourceDir == null) {
            throw new IllegalStateException("Manager application info not found");
        }
        return ServiceStarter.commandForUserService(
                appProcess,
                managerInfo.sourceDir,
                ShizukuService.MANAGER_APPLICATION_ID,
                token, packageName, classname, processNameSuffix, callingUid, debug);
    }

    @Override
    public void onUserServiceRecordCreated(UserServiceRecord record, PackageInfo packageInfo) {
        super.onUserServiceRecordCreated(record, packageInfo);

        if (packageInfo.applicationInfo == null || packageInfo.applicationInfo.sourceDir == null) {
            return;
        }
        String packageName = packageInfo.packageName;
        ApkChangedListener listener = new ApkChangedListener() {
            @Override
            public void onApkChanged() {
                String newSourceDir = null;

                for (int userId : UsersCompat.getUserIdsNoThrow()) {
                    PackageInfo pi = Android17Compat.getPackageInfo(packageName, 0, userId);
                    if (pi != null && pi.applicationInfo != null && pi.applicationInfo.sourceDir != null) {
                        newSourceDir = pi.applicationInfo.sourceDir;
                        break;
                    }
                }

                if (newSourceDir == null) {
                    LOGGER.v("remove record %s because package %s has been removed", record.token, packageName);
                    record.removeSelf();
                } else {
                    synchronized (apkChangedListeners) {
                        if (apkChangedListeners.get(record) != this) {
                            ApkChangedObservers.stop(this);
                            return;
                        }
                        LOGGER.v("update apk listener for record %s since package %s is upgrading", record.token, packageName);
                        ApkChangedObservers.stop(this);
                        ApkChangedObservers.start(newSourceDir, this);
                    }
                }
            }
        };

        synchronized (apkChangedListeners) {
            ApkChangedListener previous = apkChangedListeners.put(record, listener);
            if (previous != null) {
                ApkChangedObservers.stop(previous);
            }
            ApkChangedObservers.start(packageInfo.applicationInfo.sourceDir, listener);
        }
    }

    @Override
    public void onUserServiceRecordRemoved(UserServiceRecord record) {
        super.onUserServiceRecordRemoved(record);
        ApkChangedListener listener;
        synchronized (apkChangedListeners) {
            listener = apkChangedListeners.remove(record);
            if (listener != null) {
                ApkChangedObservers.stop(listener);
            }
        }
    }
}
