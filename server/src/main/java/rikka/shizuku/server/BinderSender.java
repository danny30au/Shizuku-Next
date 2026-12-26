package rikka.shizuku.server;

import static android.app.ActivityManagerHidden.UID_OBSERVER_ACTIVE;
import static android.app.ActivityManagerHidden.UID_OBSERVER_CACHED;
import static android.app.ActivityManagerHidden.UID_OBSERVER_GONE;
import static android.app.ActivityManagerHidden.UID_OBSERVER_IDLE;

import android.app.ActivityManagerHidden;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.RemoteException;
import android.text.TextUtils;

import androidx.annotation.RequiresApi;

import java.io.File;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import rikka.hidden.compat.ActivityManagerApis;
import rikka.shizuku.server.util.Android17Compat;
import rikka.hidden.compat.adapter.ProcessObserverAdapter;
import rikka.hidden.compat.adapter.UidObserverAdapter;
import rikka.shizuku.server.util.Logger;

public class BinderSender {

    private static final Logger LOGGER = new Logger("BinderSender");

    private static final String PERMISSION_MANAGER = "moe.shizuku.manager.permission.MANAGER";
    private static final String PERMISSION = "moe.shizuku.manager.permission.API_V23";

    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);
    private static volatile boolean sUidObserverRegistered;

    private static volatile ShizukuService sShizukuService;

    private static final int PER_USER_RANGE = 100000;
    private static final int FIRST_ISOLATED_APP_ID = 90000;
    private static final int LAST_ISOLATED_APP_ID = 99999;

    /**
     * Running UIDs verified not to declare Shizuku permissions. Cleared on `onUidGone` (including
     * package upgrade/uninstall kills), so active non-Shizuku multi-process apps never repeat
     * PackageManager IPCs while freshly updated apps are always re-evaluated.
     */
    private static final int MAX_NON_CLIENT_UIDS = 1024;
    private static final LinkedHashSet<Integer> NON_CLIENT_UIDS = new LinkedHashSet<>(256);

    private static boolean isIsolatedUid(int uid) {
        int appId = uid % PER_USER_RANGE;
        return appId >= FIRST_ISOLATED_APP_ID && appId <= LAST_ISOLATED_APP_ID;
    }

    private static boolean isKnownNonClientUid(int uid) {
        if (!sUidObserverRegistered) {
            return false;
        }
        synchronized (NON_CLIENT_UIDS) {
            return NON_CLIENT_UIDS.contains(uid);
        }
    }

    private static void markNonClientUid(int uid) {
        if (!sUidObserverRegistered) {
            return;
        }
        synchronized (NON_CLIENT_UIDS) {
            if (NON_CLIENT_UIDS.contains(uid)) {
                return;
            }
            if (NON_CLIENT_UIDS.size() >= MAX_NON_CLIENT_UIDS) {
                Iterator<Integer> it = NON_CLIENT_UIDS.iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
            NON_CLIENT_UIDS.add(uid);
        }
    }

    static void clearNonClientUid(int uid) {
        synchronized (NON_CLIENT_UIDS) {
            NON_CLIENT_UIDS.remove(uid);
        }
    }

    private static class ProcessObserver extends ProcessObserverAdapter {

        private static final int MAX_TRACKED_PIDS = 1024;
        private static final LinkedHashSet<Integer> PID_LIST = new LinkedHashSet<>(256);

        private static boolean trackPidLocked(int pid) {
            if (PID_LIST.contains(pid)) {
                return false;
            }
            if (PID_LIST.size() >= MAX_TRACKED_PIDS) {
                Iterator<Integer> it = PID_LIST.iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
            PID_LIST.add(pid);
            return true;
        }

        @Override
        public void onForegroundActivitiesChanged(int pid, int uid, boolean foregroundActivities) throws RemoteException {
            if (!foregroundActivities || isIsolatedUid(uid) || isKnownNonClientUid(uid)) {
                return;
            }
            LOGGER.d("onForegroundActivitiesChanged: pid=%d, uid=%d, foregroundActivities=true", pid, uid);

            synchronized (PID_LIST) {
                if (!trackPidLocked(pid)) {
                    return;
                }
            }

            sendBinder(uid, pid);
        }

        @Override
        public void onProcessDied(int pid, int uid) {
            synchronized (PID_LIST) {
                PID_LIST.remove(pid);
            }
        }

        @Override
        public void onProcessStateChanged(int pid, int uid, int procState) throws RemoteException {
            if (isIsolatedUid(uid) || isKnownNonClientUid(uid)) {
                return;
            }
            LOGGER.d("onProcessStateChanged: pid=%d, uid=%d, procState=%d", pid, uid, procState);

            synchronized (PID_LIST) {
                if (!trackPidLocked(pid)) {
                    return;
                }
            }

            sendBinder(uid, pid);
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.N)
    private static class UidObserver extends UidObserverAdapter {

        private static final int MAX_TRACKED_UIDS = 1024;
        private static final LinkedHashSet<Integer> UID_LIST = new LinkedHashSet<>(256);

        @Override
        public void onUidActive(int uid) throws RemoteException {
            LOGGER.d("onUidActive: uid=%d", uid);

            uidStarts(uid);
        }

        @Override
        public void onUidCachedChanged(int uid, boolean cached) throws RemoteException {
            if (!cached) {
                LOGGER.d("onUidCachedChanged: uid=%d, cached=false", uid);
                uidStarts(uid);
            }
        }

        @Override
        public void onUidIdle(int uid, boolean disabled) throws RemoteException {
            // No-op: idle transitions do not start new client processes needing binders.
        }

        @Override
        public void onUidGone(int uid, boolean disabled) throws RemoteException {
            LOGGER.d("onUidGone: uid=%d, disabled=%s", uid, Boolean.toString(disabled));

            uidGone(uid);
        }

        private void uidStarts(int uid) throws RemoteException {
            if (isIsolatedUid(uid) || isKnownNonClientUid(uid)) {
                return;
            }
            synchronized (UID_LIST) {
                if (UID_LIST.contains(uid)) {
                    LOGGER.v("Uid %d already starts", uid);
                    return;
                }
                if (UID_LIST.size() >= MAX_TRACKED_UIDS) {
                    Iterator<Integer> it = UID_LIST.iterator();
                    if (it.hasNext()) {
                        it.next();
                        it.remove();
                    }
                }
                UID_LIST.add(uid);
                LOGGER.v("Uid %d starts", uid);
            }

            sendBinder(uid, -1);
        }

        private void uidGone(int uid) {
            synchronized (UID_LIST) {
                if (UID_LIST.remove(uid)) {
                    LOGGER.v("Uid %d dead", uid);
                }
            }
            clearNonClientUid(uid);
        }
    }

    private static void sendBinder(int uid, int pid) throws RemoteException {
        ShizukuService service = sShizukuService;
        if (service == null)
            return;

        List<String> packages = Android17Compat.getPackagesForUidNoThrow(uid);
        if (packages.isEmpty())
            return;

        LOGGER.d("sendBinder to uid %d: packages=%s", uid,
                packages.size() == 1 ? packages.get(0) : TextUtils.join(", ", packages));

        int userId = uid / PER_USER_RANGE;
        boolean matchedAnyCandidate = false;
        for (int i = 0, size = packages.size(); i < size; i++) {
            String packageName = packages.get(i);
            PackageInfo pi = Android17Compat.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS, userId);
            if (pi == null || pi.requestedPermissions == null)
                continue;

            boolean hasManager = false;
            boolean hasApi = false;
            for (String perm : pi.requestedPermissions) {
                if (PERMISSION_MANAGER.equals(perm)) {
                    hasManager = true;
                    break;
                }
                if (PERMISSION.equals(perm)) {
                    hasApi = true;
                }
            }

            if (hasManager) {
                matchedAnyCandidate = true;
                boolean granted;
                if (pid == -1)
                    granted = Android17Compat.checkPermission(PERMISSION_MANAGER, uid) == PackageManager.PERMISSION_GRANTED;
                else
                    granted = Android17Compat.checkPermission(PERMISSION_MANAGER, pid, uid) == PackageManager.PERMISSION_GRANTED;

                if (granted) {
                    ShizukuService.sendBinderToManager(service, userId);
                    return;
                }
            } else if (hasApi) {
                matchedAnyCandidate = true;
                ShizukuService.sendBinderToUserApp(service, packageName, userId);
                return;
            }
        }
        if (!matchedAnyCandidate) {
            markNonClientUid(uid);
        }
    }

    public static void register(ShizukuService shizukuService) {
        sShizukuService = shizukuService;
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }

        try {
            ActivityManagerApis.registerProcessObserver(new ProcessObserver());
        } catch (Throwable tr) {
            LOGGER.e(tr, "registerProcessObserver");
        }

        if (Build.VERSION.SDK_INT >= 26) {
            int flags = UID_OBSERVER_GONE | UID_OBSERVER_ACTIVE;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                flags |= UID_OBSERVER_CACHED;
            }
            try {
                ActivityManagerApis.registerUidObserver(new UidObserver(), flags,
                        ActivityManagerHidden.PROCESS_STATE_UNKNOWN,
                        null);
                sUidObserverRegistered = true;
            } catch (Throwable tr) {
                LOGGER.e(tr, "registerUidObserver");
            }
        }
    }
}
