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

    private static volatile ShizukuService sShizukuService;

    private static class ProcessObserver extends ProcessObserverAdapter {

        private static final int MAX_TRACKED_PIDS = 1024;
        private static final Set<Integer> PID_LIST = new HashSet<>();

        private static void pruneDeadPidsLocked() {
            if (PID_LIST.size() < MAX_TRACKED_PIDS) {
                return;
            }
            Iterator<Integer> it = PID_LIST.iterator();
            while (it.hasNext()) {
                if (!new File("/proc/" + it.next()).exists()) {
                    it.remove();
                }
            }
            if (PID_LIST.size() >= MAX_TRACKED_PIDS) {
                PID_LIST.clear();
            }
        }

        @Override
        public void onForegroundActivitiesChanged(int pid, int uid, boolean foregroundActivities) throws RemoteException {
            LOGGER.d("onForegroundActivitiesChanged: pid=%d, uid=%d, foregroundActivities=%s", pid, uid, foregroundActivities ? "true" : "false");

            synchronized (PID_LIST) {
                if (!foregroundActivities) {
                    return;
                }
                pruneDeadPidsLocked();
                if (!PID_LIST.add(pid)) {
                    return;
                }
            }

            sendBinder(uid, pid);
        }

        @Override
        public void onProcessDied(int pid, int uid) {
            LOGGER.d("onProcessDied: pid=%d, uid=%d", pid, uid);

            synchronized (PID_LIST) {
                PID_LIST.remove(pid);
            }
        }

        @Override
        public void onProcessStateChanged(int pid, int uid, int procState) throws RemoteException {
            LOGGER.d("onProcessStateChanged: pid=%d, uid=%d, procState=%d", pid, uid, procState);

            synchronized (PID_LIST) {
                pruneDeadPidsLocked();
                if (!PID_LIST.add(pid)) {
                    return;
                }
            }

            sendBinder(uid, pid);
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.N)
    private static class UidObserver extends UidObserverAdapter {

        private static final int MAX_TRACKED_UIDS = 1024;
        private static final int PER_USER_RANGE = 100000;
        private static final int FIRST_ISOLATED_APP_ID = 90000;
        private static final int LAST_ISOLATED_APP_ID = 99999;
        private static final Set<Integer> UID_LIST = new LinkedHashSet<>();

        private static boolean isIsolatedUid(int uid) {
            int appId = uid % PER_USER_RANGE;
            return appId >= FIRST_ISOLATED_APP_ID && appId <= LAST_ISOLATED_APP_ID;
        }

        @Override
        public void onUidActive(int uid) throws RemoteException {
            LOGGER.d("onUidActive: uid=%d", uid);

            uidStarts(uid);
        }

        @Override
        public void onUidCachedChanged(int uid, boolean cached) throws RemoteException {
            LOGGER.d("onUidCachedChanged: uid=%d, cached=%s", uid, Boolean.toString(cached));

            if (!cached) {
                uidStarts(uid);
            }
        }

        @Override
        public void onUidIdle(int uid, boolean disabled) throws RemoteException {
            LOGGER.d("onUidIdle: uid=%d, disabled=%s", uid, Boolean.toString(disabled));

            uidStarts(uid);
        }

        @Override
        public void onUidGone(int uid, boolean disabled) throws RemoteException {
            LOGGER.d("onUidGone: uid=%d, disabled=%s", uid, Boolean.toString(disabled));

            uidGone(uid);
        }

        private void uidStarts(int uid) throws RemoteException {
            if (isIsolatedUid(uid)) {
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

        int userId = uid / 100000;
        for (String packageName : packages) {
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
                ShizukuService.sendBinderToUserApp(service, packageName, userId);
                return;
            }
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
            int flags = UID_OBSERVER_GONE | UID_OBSERVER_IDLE | UID_OBSERVER_ACTIVE;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                flags |= UID_OBSERVER_CACHED;
            }
            try {
                ActivityManagerApis.registerUidObserver(new UidObserver(), flags,
                        ActivityManagerHidden.PROCESS_STATE_UNKNOWN,
                        null);
            } catch (Throwable tr) {
                LOGGER.e(tr, "registerUidObserver");
            }
        }
    }
}
