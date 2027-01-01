package rikka.shizuku.server.util;

import android.content.pm.UserInfo;
import android.os.DeadObjectException;
import android.os.IBinder;
import android.os.ServiceManager;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import rikka.hidden.compat.UserManagerApis;
import rikka.shizuku.server.ServerLog;

/**
 * The users on the device, asked in every shape the platform has answered to.
 *
 * The bundled hidden-api compat library calls {@code IUserManager#getUsers(boolean, boolean,
 * boolean)} on everything from Android 11 up, and compiles its fallback to the one-boolean
 * spelling into the pre-11 branch only. AOSP has declared both shapes - one boolean up to Android
 * 10, three since - so a platform that answers the other one leaves that call throwing
 * {@link NoSuchMethodError}, which {@code getUserIdsNoThrow} catches as {@code Throwable} and
 * answers with {@code {0}}, without a word about it.
 *
 * The device then reads as single-user: every app in a work profile, a Secure Folder or a second
 * account is missing from the lists this server builds, and nothing anywhere says why. That is the
 * failure this class exists to make impossible, or at least visible - it is the same shape of bug
 * as the permission manager's device id, which Android17Compat handles the same way.
 */
public final class UsersCompat {

    private static final String TAG = "ShizukuUsersCompat";

    private static final Class<?>[][] SIG_GET_USERS = {
            {boolean.class, boolean.class, boolean.class},
            {boolean.class}
    };
    private static final Object[] THREE_BOOLEANS = {true, true, true};
    private static final Object[] ONE_BOOLEAN = {true};

    private static volatile Object sUserManager;
    private static volatile boolean sUserManagerFailed;
    private static volatile BinderCompat.ResolvedMethod sGetUsersMethod;
    private static volatile BinderCompat.ResolvedMethod sGetUserInfoMethod;
    private static volatile BinderCompat.ResolvedMethod sIsUserUnlockedMethod;
    private static volatile boolean sIsUserUnlockedResolved;
    private static volatile boolean sGetUserInfoFallback;
    private static volatile String sLastLoggedUserIds;

    private UsersCompat() {
    }

    private static Object userManager() {
        if (sUserManager == null && !sUserManagerFailed) {
            synchronized (UsersCompat.class) {
                if (sUserManager == null && !sUserManagerFailed) {
                    try {
                        IBinder binder = ServiceManager.getService("user");
                        Class<?> stub = Class.forName("android.os.IUserManager$Stub");
                        sUserManager = stub.getDeclaredMethod("asInterface", IBinder.class)
                                .invoke(null, binder);
                    } catch (Throwable tr) {
                        sUserManagerFailed = true;
                        Log.w(TAG, "no user manager to ask", tr);
                    }
                }
            }
        }
        return sUserManager;
    }

    /**
     * The users on the device, or the primary user alone when nothing can be read.
     */
    public static Collection<Integer> getUserIdsNoThrow() {
        Object um = userManager();
        if (um == null) {
            return Collections.singletonList(0);
        }

        BinderCompat.ResolvedMethod resolved = sGetUsersMethod;
        if (resolved == null || resolved.ownerClass != um.getClass()) {
            resolved = BinderCompat.resolveFirst(um, "getUsers", SIG_GET_USERS);
            sGetUsersMethod = resolved;
        }

        BinderCompat.Invocation outcome;
        if (resolved != null) {
            Object[] args = resolved.variant == 0 ? THREE_BOOLEANS : ONE_BOOLEAN;
            outcome = BinderCompat.invokeResolved(resolved.method, um, args);
        } else {
            outcome = BinderCompat.invokeFirst(um, "getUsers", THREE_BOOLEANS, ONE_BOOLEAN);
        }

        if (outcome.thrown instanceof DeadObjectException) {
            sUserManager = null;
            return Collections.singletonList(0);
        }

        if (outcome.ran) {
            Set<Integer> ids = extractUserIds(outcome.result);
            if (!ids.isEmpty()) {
                String summary = ids.toString();
                if (!summary.equals(sLastLoggedUserIds)) {
                    sLastLoggedUserIds = summary;
                    Log.i(TAG, "users on this device: " + summary);
                }
                return ids;
            }
        }

        if (outcome.thrown == null) {
            ServerLog.mark("could not read the users of this device: no getUsers signature accepted "
                    + "the call, so apps belonging to any user other than the primary are not listed");
        }
        return Collections.singletonList(0);
    }

    private static Set<Integer> extractUserIds(Object raw) {
        if (!(raw instanceof List<?> users)) {
            return Collections.emptySet();
        }
        Set<Integer> ids = new LinkedHashSet<>(users.size());
        for (int i = 0, size = users.size(); i < size; i++) {
            if (users.get(i) instanceof UserInfo info) {
                ids.add(info.id);
            }
        }
        return ids;
    }

    /**
     * Metadata for [userId], or null when the platform cannot supply it.
     */
    public static UserInfo getUserInfoNoThrow(int userId) {
        if (!sGetUserInfoFallback) {
            try {
                return UserManagerApis.getUserInfo(userId);
            } catch (NoSuchMethodError e) {
                sGetUserInfoFallback = true;
            } catch (Throwable tr) {
                Log.w(TAG, "could not read user info for user " + userId, tr);
                return null;
            }
        }
        try {
            Object um = userManager();
            if (um != null) {
                BinderCompat.ResolvedMethod resolved = sGetUserInfoMethod;
                if (resolved == null || resolved.ownerClass != um.getClass()) {
                    resolved = BinderCompat.resolveFirst(um, "getUserInfo", new Class<?>[]{int.class});
                    sGetUserInfoMethod = resolved;
                }
                if (resolved != null) {
                    BinderCompat.Invocation outcome = BinderCompat.invokeResolved(resolved.method, um, userId);
                    if (outcome.ran) {
                        return outcome.result instanceof UserInfo info ? info : null;
                    }
                    if (outcome.thrown instanceof DeadObjectException) {
                        sUserManager = null;
                    }
                }
            }
            return null;
        } catch (Throwable tr) {
            Log.w(TAG, "could not read user info for user " + userId, tr);
            return null;
        }
    }

    /**
     * Whether the user's credential-encrypted storage is available, i.e. the user has unlocked since
     * boot; null when the platform cannot be asked.
     */
    public static Boolean isUserUnlocked(int userId) {
        Object um = userManager();
        if (um == null) {
            return null;
        }
        Method method = resolveIsUserUnlocked(um);
        if (method == null) {
            return null;
        }
        BinderCompat.Invocation outcome = BinderCompat.invokeResolved(method, um, userId);
        if (outcome.ran && outcome.result instanceof Boolean unlocked) {
            return unlocked;
        }
        if (outcome.thrown instanceof DeadObjectException) {
            sUserManager = null;
        }
        return null;
    }

    private static Method resolveIsUserUnlocked(Object um) {
        BinderCompat.ResolvedMethod resolved = sIsUserUnlockedMethod;
        if (resolved != null && resolved.ownerClass == um.getClass()) {
            return resolved.method;
        }
        if (!sIsUserUnlockedResolved) {
            synchronized (UsersCompat.class) {
                if (!sIsUserUnlockedResolved) {
                    sIsUserUnlockedMethod = BinderCompat.resolveFirst(um, "isUserUnlocked", new Class<?>[]{int.class});
                    sIsUserUnlockedResolved = true;
                }
            }
        }
        BinderCompat.ResolvedMethod cached = sIsUserUnlockedMethod;
        return cached != null ? cached.method : null;
    }
}
