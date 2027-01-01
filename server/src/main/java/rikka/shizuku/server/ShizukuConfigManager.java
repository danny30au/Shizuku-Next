package rikka.shizuku.server;

import static rikka.shizuku.server.ServerConstants.PERMISSION;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.AtomicFile;
import android.util.JsonReader;
import android.util.JsonToken;
import android.util.JsonWriter;

import androidx.annotation.Nullable;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import rikka.shizuku.server.util.Android17Compat;
import rikka.shizuku.server.util.InstalledPackagesCompat;
import rikka.shizuku.server.util.UserHandleCompat;
import rikka.shizuku.server.util.UsersCompat;
import rikka.shizuku.server.ktx.HandlerKt;

public class ShizukuConfigManager extends ConfigManager {

    private static final long WRITE_DELAY = 10 * 1000;

    /**
     * How android.os.UserHandle divides a UID into a user and an app id. Written out because the
     * server runs in a process where the class is not there to ask.
     */
    private static final int PER_USER_RANGE = 100000;

    private static final File FILE = new File("/data/user_de/0/com.android.shell/shizuku.json");
    private static final AtomicFile ATOMIC_FILE = new AtomicFile(FILE);

    private static boolean containsPermission(String[] permissions, String target) {
        if (permissions == null || permissions.length == 0) return false;
        for (String p : permissions) {
            if (target.equals(p)) return true;
        }
        return false;
    }

    public static ShizukuConfig load() {
        FileInputStream stream;
        try {
            stream = ATOMIC_FILE.openRead();
        } catch (FileNotFoundException e) {
            LOGGER.i("no existing config file " + ATOMIC_FILE.getBaseFile() + "; starting empty");
            return new ShizukuConfig();
        }

        ShizukuConfig config = null;
        try (JsonReader reader = new JsonReader(
                new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8)))) {
            config = readConfig(reader);
        } catch (Throwable tr) {
            LOGGER.w(tr, "load config");
        } finally {
            try {
                stream.close();
            } catch (IOException ignored) {
            }
        }
        return config != null ? config : new ShizukuConfig();
    }

    @Nullable
    private static ShizukuConfig readConfig(JsonReader reader) throws IOException {
        if (reader.peek() == JsonToken.NULL) {
            reader.nextNull();
            return null;
        }
        ShizukuConfig config = new ShizukuConfig();
        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            if ("version".equals(name)) {
                if (reader.peek() == JsonToken.NULL) {
                    reader.nextNull();
                } else {
                    config.version = reader.nextInt();
                }
            } else if ("packages".equals(name)) {
                if (reader.peek() == JsonToken.NULL) {
                    reader.nextNull();
                    config.packages = new ArrayList<>();
                } else {
                    List<ShizukuConfig.PackageEntry> list = new ArrayList<>();
                    reader.beginArray();
                    while (reader.hasNext()) {
                        ShizukuConfig.PackageEntry entry = readPackageEntry(reader);
                        if (entry != null) {
                            list.add(entry);
                        }
                    }
                    reader.endArray();
                    config.packages = list;
                }
            } else {
                reader.skipValue();
            }
        }
        reader.endObject();
        return config;
    }

    @Nullable
    private static ShizukuConfig.PackageEntry readPackageEntry(JsonReader reader) throws IOException {
        if (reader.peek() == JsonToken.NULL) {
            reader.nextNull();
            return null;
        }
        int uid = 0;
        int flags = 0;
        List<String> packages = new ArrayList<>();
        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            if ("uid".equals(name)) {
                if (reader.peek() == JsonToken.NULL) {
                    reader.nextNull();
                } else {
                    uid = reader.nextInt();
                }
            } else if ("flags".equals(name)) {
                if (reader.peek() == JsonToken.NULL) {
                    reader.nextNull();
                } else {
                    flags = reader.nextInt();
                }
            } else if ("packages".equals(name)) {
                if (reader.peek() == JsonToken.NULL) {
                    reader.nextNull();
                } else {
                    reader.beginArray();
                    while (reader.hasNext()) {
                        if (reader.peek() == JsonToken.NULL) {
                            reader.nextNull();
                        } else {
                            packages.add(reader.nextString());
                        }
                    }
                    reader.endArray();
                }
            } else {
                reader.skipValue();
            }
        }
        reader.endObject();
        ShizukuConfig.PackageEntry entry = new ShizukuConfig.PackageEntry(uid, flags);
        entry.packages = packages;
        return entry;
    }

    public static void write(ShizukuConfig config) {
        if (config == null) {
            return;
        }
        List<ShizukuConfig.PackageEntry> snapshot = new ArrayList<>(
                config.packages != null ? config.packages.size() : 0);
        if (config.packages != null) {
            for (ShizukuConfig.PackageEntry entry : config.packages) {
                ShizukuConfig.PackageEntry copy = new ShizukuConfig.PackageEntry(entry.uid, entry.flags);
                if (entry.packages != null && !entry.packages.isEmpty()) {
                    copy.packages = new ArrayList<>(entry.packages);
                }
                snapshot.add(copy);
            }
        }
        writeSnapshot(config.version, snapshot);
    }

    private static void writeSnapshot(int version, List<ShizukuConfig.PackageEntry> entries) {
        synchronized (ATOMIC_FILE) {
            FileOutputStream stream;
            try {
                stream = ATOMIC_FILE.startWrite();
            } catch (IOException e) {
                LOGGER.w("failed to write state: " + e);
                return;
            }

            try {
                JsonWriter writer = new JsonWriter(
                        new BufferedWriter(new OutputStreamWriter(stream, StandardCharsets.UTF_8)));
                writer.beginObject();
                writer.name("version").value(version);
                writer.name("packages").beginArray();
                for (int i = 0, count = entries.size(); i < count; i++) {
                    ShizukuConfig.PackageEntry entry = entries.get(i);
                    writer.beginObject();
                    writer.name("uid").value(entry.uid);
                    writer.name("flags").value(entry.flags);
                    writer.name("packages").beginArray();
                    if (entry.packages != null) {
                        for (int j = 0, pCount = entry.packages.size(); j < pCount; j++) {
                            writer.value(entry.packages.get(j));
                        }
                    }
                    writer.endArray();
                    writer.endObject();
                }
                writer.endArray();
                writer.endObject();
                writer.flush();

                ATOMIC_FILE.finishWrite(stream);
                LOGGER.v("config saved");
            } catch (Throwable tr) {
                LOGGER.w(tr, "can't save %s, restoring backup.", ATOMIC_FILE.getBaseFile());
                ATOMIC_FILE.failWrite(stream);
            }
        }
    }

    private final Runnable mWriteRunner = new Runnable() {

        @Override
        public void run() {
            int version;
            List<ShizukuConfig.PackageEntry> snapshot;
            synchronized (ShizukuConfigManager.this) {
                version = config.version;
                snapshot = new ArrayList<>(config.packages.size());
                for (int i = 0, count = config.packages.size(); i < count; i++) {
                    ShizukuConfig.PackageEntry entry = config.packages.get(i);
                    ShizukuConfig.PackageEntry copy = new ShizukuConfig.PackageEntry(entry.uid, entry.flags);
                    if (entry.packages != null && !entry.packages.isEmpty()) {
                        copy.packages = new ArrayList<>(entry.packages);
                    }
                    snapshot.add(copy);
                }
            }
            writeSnapshot(version, snapshot);
        }
    };

    private static final class UidIndex {
        static final UidIndex EMPTY = new UidIndex(new int[0], new ShizukuConfig.PackageEntry[0]);
        final int[] uids;
        final ShizukuConfig.PackageEntry[] entries;

        UidIndex(int[] uids, ShizukuConfig.PackageEntry[] entries) {
            this.uids = uids;
            this.entries = entries;
        }

        @Nullable
        ShizukuConfig.PackageEntry get(int uid) {
            int idx = Arrays.binarySearch(uids, uid);
            return idx >= 0 ? entries[idx] : null;
        }
    }

    private final ShizukuConfig config;
    private volatile UidIndex packageIndex = UidIndex.EMPTY;
    /** UIDs updated or removed before startup reconciliation completes, so reconciliation does not overwrite them. */
    private final Set<Integer> mutatedUids = new HashSet<>();
    private final AtomicBoolean reconciled = new AtomicBoolean(false);
    private boolean reconciliationFinished = false;

    /**
     * What this device had installed when the config was read, handed on once to whoever lists the
     * same packages next ([takeInstalledSnapshot]): the server listed them twice in a row at
     * start-up, the second time to find the apps to give the binder to.
     */
    private Map<Integer, List<PackageInfo>> installedSnapshot;

    /** Whether user 0 had not unlocked when the packages were listed, so the list is the partial one. */
    private volatile boolean listedWhileLocked;

    public ShizukuConfigManager() {
        ServerLog.phase("ShizukuConfigManager: load");
        this.config = load();

        boolean changed = false;
        if (config.packages == null) {
            config.packages = new ArrayList<>();
            changed = true;
        }

        for (ShizukuConfig.PackageEntry entry : config.packages) {
            if (entry.packages == null) {
                entry.packages = new ArrayList<>();
            }
        }
        rebuildIndexLocked();

        if (changed) {
            scheduleWriteLocked();
        }
        ServerLog.phase("ShizukuConfigManager: loaded " + config.packages.size() + " entries");
    }

    private void rebuildIndexLocked() {
        int n = config.packages.size();
        if (n == 0) {
            packageIndex = UidIndex.EMPTY;
            return;
        }
        int[] uids = new int[n];
        ShizukuConfig.PackageEntry[] entries = new ShizukuConfig.PackageEntry[n];
        int size = 0;
        for (int i = 0; i < n; i++) {
            ShizukuConfig.PackageEntry entry = config.packages.get(i);
            int uid = entry.uid;
            int pos = Arrays.binarySearch(uids, 0, size, uid);
            if (pos >= 0) {
                // Keep the latest entry if duplicate UIDs exist, matching Map.put semantics.
                entries[pos] = entry;
            } else {
                int ins = -(pos + 1);
                if (ins < size) {
                    System.arraycopy(uids, ins, uids, ins + 1, size - ins);
                    System.arraycopy(entries, ins, entries, ins + 1, size - ins);
                }
                uids[ins] = uid;
                entries[ins] = entry;
                size++;
            }
        }
        if (size < n) {
            uids = Arrays.copyOf(uids, size);
            entries = Arrays.copyOf(entries, size);
        }
        packageIndex = new UidIndex(uids, entries);
    }

    /**
     * Scans installed packages across users, cleans up removed entries, and syncs runtime
     * permissions. Called from the bootstrap thread after handing the binder to the manager so
     * heavy package-manager IPCs do not delay startup completion.
     */
    public void reconcileInstalledPackages() {
        if (!reconciled.compareAndSet(false, true)) {
            return;
        }
        try {
            reconcileInstalledPackagesInternal();
        } finally {
            synchronized (this) {
                reconciliationFinished = true;
                mutatedUids.clear();
            }
        }
    }

    private void reconcileInstalledPackagesInternal() {
        ServerLog.phase("ShizukuConfigManager: reconcile start");

        // What this device has installed, read once, before a single record is removed: the loop
        // below is the only place that takes grants away, and this is the evidence it needs. A user
        // whose list cannot be read answers with an empty list, the same as a user with nothing
        // installed, so only a non-empty one counts as having read anything.
        Map<Integer, List<PackageInfo>> installed = new LinkedHashMap<>();
        // Each user's unlock state is sampled immediately before its own listing, and what was
        // seen then is what the cleanup below uses. Asked again later, a user that unlocked in
        // between would read as unlocked while the list it gave was the direct-boot-only one, and
        // the cleanup would take the grant away from every app that is not direct-boot aware.
        Boolean user0Unlocked = UsersCompat.isUserUnlocked(0);
        listedWhileLocked = Boolean.FALSE.equals(user0Unlocked);
        Map<Integer, Boolean> unlockedAtListing = new LinkedHashMap<>();
        unlockedAtListing.put(0, user0Unlocked);
        for (int userId : UsersCompat.getUserIdsNoThrow()) {
            if (userId != 0) {
                unlockedAtListing.put(userId, UsersCompat.isUserUnlocked(userId));
            }
            ServerLog.phase("listing packages of user " + userId);
            List<PackageInfo> forUser = InstalledPackagesCompat.getInstalledPackagesNoThrow(PackageManager.GET_PERMISSIONS, userId);
            ServerLog.phase("listed " + forUser.size() + " packages of user " + userId);
            installed.put(userId, forUser);
        }
        synchronized (this) {
            installedSnapshot = installed;
        }

        List<ShizukuConfig.PackageEntry> snapshotEntries;
        synchronized (this) {
            snapshotEntries = new ArrayList<>(config.packages);
        }

        Map<Integer, List<String>> installedByUid;
        if (snapshotEntries.isEmpty()) {
            installedByUid = Collections.emptyMap();
        } else {
            // Only index UIDs that actually have config entries rather than allocating a list for
            // every installed package on the device.
            Set<Integer> trackedUids = new HashSet<>(snapshotEntries.size() * 2);
            for (ShizukuConfig.PackageEntry entry : snapshotEntries) {
                trackedUids.add(entry.uid);
            }
            installedByUid = new HashMap<>(trackedUids.size() * 2);
            for (List<PackageInfo> forUser : installed.values()) {
                if (forUser == null) continue;
                for (PackageInfo pi : forUser) {
                    if (pi != null && pi.applicationInfo != null && pi.packageName != null
                            && trackedUids.contains(pi.applicationInfo.uid)) {
                        List<String> list = installedByUid.get(pi.applicationInfo.uid);
                        if (list == null) {
                            list = new ArrayList<>(1);
                            installedByUid.put(pi.applicationInfo.uid, list);
                        }
                        list.add(pi.packageName);
                    }
                }
            }
        }

        // Which users can be believed about what they have installed. Before a user's first unlock
        // the package manager lists only the apps that are direct-boot aware, and every other app
        // reads as not installed - which is exactly what the loop below acts on by removing the
        // record, and the record is the grant. A server started before the unlock (the manager
        // starts it there, to have it up when the PIN is typed) would have taken the permission away
        // from every app that is not direct-boot aware. So no record of a user that is not known to
        // be unlocked is removed; the next start, after the unlock, does the clean-up.
        Map<Integer, Boolean> believable = new LinkedHashMap<>();
        boolean changed = false;

        for (ShizukuConfig.PackageEntry entry : snapshotEntries) {
            List<String> entryPackages;
            synchronized (this) {
                if (mutatedUids.contains(entry.uid)) {
                    continue;
                }
                if (entry.packages == null) {
                    entry.packages = new ArrayList<>();
                }
                entryPackages = new ArrayList<>(entry.packages);
            }

            int entryUser = entry.uid / PER_USER_RANGE;
            Boolean believed = believable.get(entryUser);
            if (believed == null) {
                // The state that was true when this user's packages were listed, not the state
                // now: an unlock in between makes the partial list look complete.
                Boolean unlocked = unlockedAtListing.get(entryUser);
                believed = Boolean.TRUE.equals(unlocked);
                believable.put(entryUser, believed);
                if (!believed) {
                    ServerLog.mark("user " + entryUser + " is "
                            + (unlocked == null ? "not known to be unlocked" : "locked")
                            + ": its permission records are kept as they are, and the clean-up is put off to a later start");
                }
            }
            if (!believed) {
                continue;
            }

            Set<String> packages = packagesStillThere(entry.uid, entryPackages, installed, installedByUid);
            if (packages == null) {
                // Nothing could be read for this UID, which is not the same as reading that it is
                // gone: dropping the record here would revoke its apps over a question that was
                // never answered.
                LOGGER.w("cannot tell whether uid %d still has packages; keeping its config", entry.uid);
                continue;
            }

            synchronized (this) {
                if (mutatedUids.contains(entry.uid)) {
                    continue;
                }
                if (packages.isEmpty()) {
                    LOGGER.i("remove config for uid %d since it has gone", entry.uid);
                    config.packages.remove(entry);
                    rebuildIndexLocked();
                    changed = true;
                    continue;
                }

                boolean packagesChanged = true;
                for (String packageName : entry.packages) {
                    if (packages.contains(packageName)) {
                        packagesChanged = false;
                        break;
                    }
                }

                final List<String> currentPackages = entry.packages;
                final int rawSize = currentPackages.size();
                if (rawSize > 1) {
                    Set<String> s = new LinkedHashSet<>(currentPackages);
                    if (s.size() < rawSize) {
                        LOGGER.w("entry.packages has duplicate! Shrunk. (%d -> %d)", rawSize, s.size());
                        entry.packages = new ArrayList<>(s);
                        changed = true;
                    }
                }

                if (packagesChanged) {
                    LOGGER.i("remove config for uid %d since the packages for it changed", entry.uid);
                    config.packages.remove(entry);
                    rebuildIndexLocked();
                    changed = true;
                }
            }
        }

        for (List<PackageInfo> forUser : installed.values()) {
            if (forUser == null) continue;
            for (PackageInfo pi : forUser) {
                if (pi == null
                        || pi.packageName == null
                        || pi.applicationInfo == null
                        || pi.requestedPermissions == null
                        || !containsPermission(pi.requestedPermissions, PERMISSION)) {
                    continue;
                }

                int uid = pi.applicationInfo.uid;
                boolean allowed;
                try {
                    allowed = Android17Compat.checkPermission(PERMISSION, uid) == PackageManager.PERMISSION_GRANTED;
                } catch (Throwable e) {
                    LOGGER.w("checkPermission");
                    continue;
                }

                if (!allowed) {
                    // The platform not holding the permission is not the user having taken it
                    // away. This file is the copy that decides whether a client is allowed, and
                    // it is what the manager writes when somebody allows an app; overwriting it
                    // with the platform's answer here is how an app that the user had granted
                    // came back without permission after every restart, because the platform's
                    // grant was missing for it while the record still said allowed (issue #145).
                    // A record that is there - allowed or denied - is a decision somebody made,
                    // so it is kept. A grant that the platform lost is put back below, and a
                    // record that has nothing to say about the app stays out of the way.
                    ShizukuConfig.PackageEntry recorded;
                    synchronized (this) {
                        if (mutatedUids.contains(uid)) {
                            continue;
                        }
                        recorded = findLocked(uid);
                    }
                    if (recorded == null || !recorded.isAllowed()) {
                        continue;
                    }

                    if (!Android17Compat.grantRuntimePermission(pi.packageName, PERMISSION,
                            UserHandleCompat.getUserId(uid))) {
                        LOGGER.w("could not restore %s for %s", PERMISSION, pi.packageName);
                    }
                    continue;
                }

                List<String> packages = Collections.singletonList(pi.packageName);
                synchronized (this) {
                    if (!mutatedUids.contains(uid)
                            && updateLocked(uid, packages, ConfigManager.MASK_PERMISSION, ConfigManager.FLAG_ALLOWED)) {
                        changed = true;
                    }
                }
            }
        }

        if (changed) {
            synchronized (this) {
                scheduleWriteLocked();
            }
        }
        ServerLog.phase("ShizukuConfigManager: reconcile done");
    }

    /** Whether the packages were listed before user 0 had unlocked, which makes the list a partial one. */
    public boolean wasListedWhileLocked() {
        return listedWhileLocked;
    }

    /**
     * The installed packages read when the config was loaded, once; null if there are none or they
     * were already taken. Per user, and an empty list for a user means it could not be read.
     */
    @Nullable
    public synchronized Map<Integer, List<PackageInfo>> takeInstalledSnapshot() {
        Map<Integer, List<PackageInfo>> snapshot = installedSnapshot;
        installedSnapshot = null;
        return snapshot;
    }

    /** Drops any unconsumed startup package snapshot so the PackageInfo lists can be reclaimed. */
    public synchronized void clearInstalledSnapshot() {
        installedSnapshot = null;
    }

    /**
     * The packages a UID still has, or null when nothing could be read about it.
     *
     * The server used to call the compat library's no-throw packages-for-UID here and treat an
     * empty list as an answer, which is how a lookup that never got through managed to remove a
     * record - and the record is the grant. The platform is asked in its throwing spelling
     * instead, so a call that throws is an answer about the reading rather than about the UID, and
     * the installed list of the UID's own user is read alongside it: the two together are what
     * [UidPackages] is handed to decide, and it hands back null when neither of them spoke.
     */
    @Nullable
    private static Set<String> packagesStillThere(
            int uid,
            List<String> expectedPackages,
            Map<Integer, List<PackageInfo>> installed,
            Map<Integer, List<String>> installedByUid) {
        List<PackageInfo> forUser = installed.get(uid / PER_USER_RANGE);

        // Null rather than an empty list when the user's list could not be read: an empty
        // enumeration and a user with nothing installed look the same, and the difference is what
        // decides whether a record may be removed.
        List<String> named = null;
        if (forUser != null && !forUser.isEmpty()) {
            List<String> found = installedByUid.get(uid);
            named = found != null ? found : Collections.emptyList();
            // Fast path: the installed-packages snapshot already confirms one of the expected
            // packages is still installed for this UID, so we can skip the per-UID binder lookup.
            if (found != null && !found.isEmpty() && !expectedPackages.isEmpty()) {
                for (String pkg : expectedPackages) {
                    if (found.contains(pkg)) {
                        return new LinkedHashSet<>(found);
                    }
                }
            }
        }

        String[] lookup = Android17Compat.getPackagesForUid(uid);

        return UidPackages.of(lookup, named);
    }

    private void scheduleWriteLocked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (HandlerKt.getWorkerHandler().hasCallbacks(mWriteRunner)) {
                return;
            }
        } else {
            HandlerKt.getWorkerHandler().removeCallbacks(mWriteRunner);
        }
        HandlerKt.getWorkerHandler().postDelayed(mWriteRunner, WRITE_DELAY);
    }

    private ShizukuConfig.PackageEntry findLocked(int uid) {
        return packageIndex.get(uid);
    }

    @Nullable
    public ShizukuConfig.PackageEntry find(int uid) {
        return packageIndex.get(uid);
    }

    private boolean updateLocked(int uid, List<String> packages, int mask, int values) {
        ShizukuConfig.PackageEntry entry = findLocked(uid);
        boolean changed = false;
        if (entry == null) {
            entry = new ShizukuConfig.PackageEntry(uid, mask & values);
            config.packages.add(entry);
            rebuildIndexLocked();
            changed = true;
        } else {
            int newValue = (entry.flags & ~mask) | (mask & values);
            if (newValue != entry.flags) {
                entry.flags = newValue;
                changed = true;
            }
        }
        if (packages != null && !packages.isEmpty()) {
            List<String> current = entry.packages;
            List<String> updated = null;
            for (String packageName : packages) {
                if (current != null && current.contains(packageName)) {
                    continue;
                }
                if (updated == null) {
                    updated = current != null ? new ArrayList<>(current) : new ArrayList<>(packages.size());
                }
                if (!updated.contains(packageName)) {
                    updated.add(packageName);
                }
            }
            if (updated != null) {
                entry.packages = updated;
                changed = true;
            }
        }
        if (changed) {
            scheduleWriteLocked();
        }
        return changed;
    }

    public void update(int uid, List<String> packages, int mask, int values) {
        synchronized (this) {
            if (!reconciliationFinished) {
                mutatedUids.add(uid);
            }
            updateLocked(uid, packages, mask, values);
        }
    }

    private void removeLocked(int uid) {
        ShizukuConfig.PackageEntry entry = findLocked(uid);
        if (entry == null) {
            return;
        }
        config.packages.remove(entry);
        rebuildIndexLocked();
        scheduleWriteLocked();
    }

    public void remove(int uid) {
        synchronized (this) {
            if (!reconciliationFinished) {
                mutatedUids.add(uid);
            }
            removeLocked(uid);
        }
    }
}
