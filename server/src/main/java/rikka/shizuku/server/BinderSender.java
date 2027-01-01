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

import java.util.Arrays;
import java.util.List;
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
     * Zero-allocation bounded primitive integer set with O(1) lookup, insertion, deletion, and
     * exact FIFO eviction. ProcessObserver and UidObserver callbacks fire on every OS-wide
     * process/UID transition; storing primitives in contiguous open-addressed + intrusive-list
     * arrays eliminates per-event Integer boxing and GC churn in the long-lived server process.
     */
    private static final class BoundedIntSet {
        private static final int EMPTY = -1;

        private final int maxEntries;
        private final int mask;
        private final int[] table;
        private final int[] values;
        private final int[] prev;
        private final int[] next;
        private int head = EMPTY;
        private int tail = EMPTY;
        private int freeHead;
        private int size = 0;

        BoundedIntSet(int maxEntries) {
            this.maxEntries = maxEntries;
            int tableSize = 1;
            int minTableSize = Math.max(4, maxEntries * 2);
            while (tableSize < minTableSize) {
                tableSize <<= 1;
            }
            this.mask = tableSize - 1;
            this.table = new int[tableSize];
            Arrays.fill(this.table, EMPTY);
            this.values = new int[maxEntries];
            this.prev = new int[maxEntries];
            this.next = new int[maxEntries];
            for (int i = 0; i < maxEntries - 1; i++) {
                this.next[i] = i + 1;
            }
            this.next[maxEntries - 1] = EMPTY;
            this.freeHead = 0;
        }

        private int hash(int value) {
            int h = value * 0x9E3779B9;
            return (h ^ (h >>> 16)) & mask;
        }

        private int findSlot(int value) {
            int slot = hash(value);
            while (true) {
                int node = table[slot];
                if (node == EMPTY) {
                    return EMPTY;
                }
                if (values[node] == value) {
                    return slot;
                }
                slot = (slot + 1) & mask;
            }
        }

        private void removeSlot(int slot) {
            int hole = slot;
            int probe = (hole + 1) & mask;
            while (true) {
                int node = table[probe];
                if (node == EMPTY) {
                    table[hole] = EMPTY;
                    return;
                }
                int ideal = hash(values[node]);
                if (((hole - ideal) & mask) < ((probe - ideal) & mask)) {
                    table[hole] = node;
                    hole = probe;
                }
                probe = (probe + 1) & mask;
            }
        }

        private void unlinkNode(int node) {
            int p = prev[node];
            int n = next[node];
            if (p != EMPTY) {
                next[p] = n;
            } else {
                head = n;
            }
            if (n != EMPTY) {
                prev[n] = p;
            } else {
                tail = p;
            }
            prev[node] = EMPTY;
            next[node] = freeHead;
            freeHead = node;
            size--;
        }

        private void insertNode(int node, int value) {
            values[node] = value;
            prev[node] = tail;
            next[node] = EMPTY;
            if (tail != EMPTY) {
                next[tail] = node;
            } else {
                head = node;
            }
            tail = node;
            size++;

            int slot = hash(value);
            while (table[slot] != EMPTY) {
                slot = (slot + 1) & mask;
            }
            table[slot] = node;
        }

        synchronized boolean contains(int value) {
            return findSlot(value) != EMPTY;
        }

        synchronized boolean add(int value) {
            if (findSlot(value) != EMPTY) {
                return false;
            }
            if (size >= maxEntries) {
                int oldest = head;
                int oldestSlot = findSlot(values[oldest]);
                if (oldestSlot != EMPTY) {
                    removeSlot(oldestSlot);
                }
                unlinkNode(oldest);
            }
            int node = freeHead;
            freeHead = next[node];
            insertNode(node, value);
            return true;
        }

        synchronized boolean remove(int value) {
            int slot = findSlot(value);
            if (slot == EMPTY) {
                return false;
            }
            int node = table[slot];
            removeSlot(slot);
            unlinkNode(node);
            return true;
        }
    }

    /**
     * Running UIDs verified not to declare Shizuku permissions. Cleared on `onUidGone` (including
     * package upgrade/uninstall kills), so active non-Shizuku multi-process apps never repeat
     * PackageManager IPCs while freshly updated apps are always re-evaluated.
     */
    private static final int MAX_NON_CLIENT_UIDS = 1024;
    private static final BoundedIntSet NON_CLIENT_UIDS = new BoundedIntSet(MAX_NON_CLIENT_UIDS);

    private static boolean isIsolatedUid(int uid) {
        int appId = uid % PER_USER_RANGE;
        return appId >= FIRST_ISOLATED_APP_ID && appId <= LAST_ISOLATED_APP_ID;
    }

    private static boolean isKnownNonClientUid(int uid) {
        return sUidObserverRegistered && NON_CLIENT_UIDS.contains(uid);
    }

    private static void markNonClientUid(int uid) {
        if (!sUidObserverRegistered) {
            return;
        }
        NON_CLIENT_UIDS.add(uid);
    }

    static void clearNonClientUid(int uid) {
        NON_CLIENT_UIDS.remove(uid);
    }

    private static class ProcessObserver extends ProcessObserverAdapter {

        private static final int MAX_TRACKED_PIDS = 1024;
        private static final BoundedIntSet PID_LIST = new BoundedIntSet(MAX_TRACKED_PIDS);

        @Override
        public void onForegroundActivitiesChanged(int pid, int uid, boolean foregroundActivities) throws RemoteException {
            if (!foregroundActivities || isIsolatedUid(uid) || isKnownNonClientUid(uid)) {
                return;
            }
            if (!PID_LIST.add(pid)) {
                return;
            }
            LOGGER.d("onForegroundActivitiesChanged: pid=%d, uid=%d, foregroundActivities=true", pid, uid);

            sendBinder(uid, pid);
        }

        @Override
        public void onProcessDied(int pid, int uid) {
            PID_LIST.remove(pid);
        }

        @Override
        public void onProcessStateChanged(int pid, int uid, int procState) throws RemoteException {
            if (isIsolatedUid(uid) || isKnownNonClientUid(uid)) {
                return;
            }
            if (!PID_LIST.add(pid)) {
                return;
            }
            LOGGER.d("onProcessStateChanged: pid=%d, uid=%d, procState=%d", pid, uid, procState);

            sendBinder(uid, pid);
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.N)
    private static class UidObserver extends UidObserverAdapter {

        private static final int MAX_TRACKED_UIDS = 1024;
        private static final BoundedIntSet UID_LIST = new BoundedIntSet(MAX_TRACKED_UIDS);

        @Override
        public void onUidActive(int uid) throws RemoteException {
            uidStarts(uid, "onUidActive");
        }

        @Override
        public void onUidCachedChanged(int uid, boolean cached) throws RemoteException {
            if (!cached) {
                uidStarts(uid, "onUidCachedChanged");
            }
        }

        @Override
        public void onUidIdle(int uid, boolean disabled) throws RemoteException {
            // No-op: idle transitions do not start new client processes needing binders.
        }

        @Override
        public void onUidGone(int uid, boolean disabled) throws RemoteException {
            uidGone(uid, disabled);
        }

        private void uidStarts(int uid, String source) throws RemoteException {
            if (isIsolatedUid(uid) || isKnownNonClientUid(uid)) {
                return;
            }
            if (!UID_LIST.add(uid)) {
                return;
            }
            LOGGER.d("%s: uid=%d", source, uid);

            sendBinder(uid, -1);
        }

        private void uidGone(int uid, boolean disabled) {
            boolean removed = UID_LIST.remove(uid);
            clearNonClientUid(uid);
            if (removed) {
                LOGGER.d("onUidGone: uid=%d, disabled=%s", uid, Boolean.toString(disabled));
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
