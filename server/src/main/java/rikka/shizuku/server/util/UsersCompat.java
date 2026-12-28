package rikka.shizuku.server.util;

import android.content.pm.UserInfo;
import android.os.IBinder;
import android.os.ServiceManager;
import android.util.Log;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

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
 *
 * So the call is made here instead, against the platform's own interface, with every known
 * signature tried in turn. A shape the method does not take is a reason to try the next; a
 * platform that refuses a call it understood is an answer rather than a wrong guess. And when
 * nothing matches, the server says so in the log the manager shows rather than reporting one user
 * and letting the rest be quietly missing.
 */
public final class UsersCompat {

    private static final String TAG = "ShizukuUsersCompat";

    /**
     * What {@code getUsers} has taken: the three-boolean spelling of every recent release, and the
     * one-boolean spelling that Android 10 declared.
     */
    private static final Object[] THREE_BOOLEANS = {true, true, true};
    private static final Object[] ONE_BOOLEAN = {true};

    private static volatile Object sUserManager;
    private static volatile boolean sUserManagerFailed;
    private static volatile Method sIsUserUnlockedMethod;
    private static volatile boolean sIsUserUnlockedResolved;
    private static volatile boolean sGetUserInfoFallback;
    private static volatile CachedMethod sResolvedGetUsersMethod;
    private static volatile Object[] sResolvedGetUsersArgs;
    private static volatile String sLastLoggedUserIds;
    private static volatile BinderCompat.ResolvedMethod sGetUserInfoMethod;
    private static final ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, List<CachedMethod>>> OVERLOAD_CACHE =
            new ConcurrentHashMap<>();

    private static final class CachedMethod {
        final Method method;
        final int paramCount;

        CachedMethod(Method method) {
            this.method = method;
            this.paramCount = method.getParameterTypes().length;
        }
    }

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
     *
     * The same contract as the library's {@code getUserIdsNoThrow}, which the callers here were
     * written against: this never throws, and it never returns an empty list, because a caller
     * iterating users would then list nothing at all.
     */
    public static Collection<Integer> getUserIdsNoThrow() {
        Object um = userManager();
        if (um == null) {
            return Collections.singletonList(0);
        }

        CachedMethod cachedMethod = sResolvedGetUsersMethod;
        Object[] cachedArgs = sResolvedGetUsersArgs;
        if (cachedMethod != null && cachedArgs != null) {
            try {
                Object res = cachedMethod.method.invoke(um, cachedArgs);
                Set<Integer> ids = extractUserIds(res);
                if (!ids.isEmpty()) {
                    return ids;
                }
            } catch (IllegalArgumentException ignored) {
                sResolvedGetUsersMethod = null;
                sResolvedGetUsersArgs = null;
            } catch (Throwable tr) {
                Log.w(TAG, "getUsers failed", tr);
                return Collections.singletonList(0);
            }
        }

        for (CachedMethod method : overloads(um, "getUsers")) {
            Invocation outcome = invokeFirst(method, um, THREE_BOOLEANS, ONE_BOOLEAN);
            if (!outcome.ran) {
                continue;
            }

            Set<Integer> ids = extractUserIds(outcome.result);
            if (!ids.isEmpty()) {
                sResolvedGetUsersMethod = method;
                sResolvedGetUsersArgs = method.paramCount == 3 ? THREE_BOOLEANS : ONE_BOOLEAN;
                String summary = ids.toString();
                if (!summary.equals(sLastLoggedUserIds)) {
                    sLastLoggedUserIds = summary;
                    Log.i(TAG, "users on this device: " + summary);
                }
                return ids;
            }
        }

        ServerLog.mark("could not read the users of this device: no getUsers signature accepted "
                + "the call, so apps belonging to any user other than the primary are not listed");
        return Collections.singletonList(0);
    }

    private static Set<Integer> extractUserIds(Object raw) {
        if (!(raw instanceof List)) {
            return Collections.emptySet();
        }
        List<?> users = (List<?>) raw;
        Set<Integer> ids = new LinkedHashSet<>(users.size());
        for (int i = 0, size = users.size(); i < size; i++) {
            Object user = users.get(i);
            if (user instanceof UserInfo) {
                ids.add(((UserInfo) user).id);
            }
        }
        return ids;
    }

    /**
     * Metadata for [userId], or null when the platform cannot supply it.
     *
     * Falls back to reflection on `IUserManager` if a future platform release changes the compiled
     * hidden-compat signature of `UserManagerApis.getUserInfo`.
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
                        return outcome.result instanceof UserInfo ? (UserInfo) outcome.result : null;
                    }
                    if (outcome.thrown instanceof android.os.DeadObjectException) {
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
     *
     * Asked of the user manager rather than inferred from what the package manager shows, because
     * what it shows is the thing that changes: before the first unlock only the apps that are
     * direct-boot aware are listed, and everything else reads as uninstalled. A server started
     * before the unlock (the manager does that, to have the server up when the PIN is typed) must
     * know which of the two it is looking at.
     */
    public static Boolean isUserUnlocked(int userId) {
        Object um = userManager();
        if (um == null) {
            return null;
        }
        try {
            Method method = isUserUnlockedMethod(um);
            if (method == null) {
                return null;
            }
            Object result = method.invoke(um, userId);
            return result instanceof Boolean ? (Boolean) result : null;
        } catch (Throwable tr) {
            Log.w(TAG, "could not ask whether user " + userId + " is unlocked", tr);
            return null;
        }
    }

    private static Method isUserUnlockedMethod(Object um) {
        if (!sIsUserUnlockedResolved) {
            synchronized (UsersCompat.class) {
                if (!sIsUserUnlockedResolved) {
                    try {
                        // The object `IUserManager$Stub.asInterface` returns is a package-private proxy, and
                        // a public method declared on one is not callable from here: reflection refuses it
                        // with an access error, which the catch below would report as "cannot tell". The
                        // interface the proxy implements is public, so the method is looked up there when
                        // the platform has it, and the proxy class remains the fallback.
                        Class<?> owner = um.getClass();
                        try {
                            Class<?> iface = Class.forName("android.os.IUserManager");
                            if (iface.isInstance(um)) {
                                owner = iface;
                            }
                        } catch (Throwable ignored) {
                            // No such interface on this platform: nothing to prefer over the proxy class.
                        }
                        sIsUserUnlockedMethod = owner.getMethod("isUserUnlocked", int.class);
                    } catch (Throwable tr) {
                        Log.w(TAG, "could not resolve isUserUnlocked", tr);
                    } finally {
                        sIsUserUnlockedResolved = true;
                    }
                }
            }
        }
        return sIsUserUnlockedMethod;
    }

    /** Every overload of [name], whatever its parameters: the shapes are tried, not guessed. */
    private static List<CachedMethod> overloads(Object target, String name) {
        Class<?> cls = target.getClass();
        ConcurrentHashMap<String, List<CachedMethod>> byMethod = OVERLOAD_CACHE.computeIfAbsent(
                cls, k -> new ConcurrentHashMap<>());
        return byMethod.computeIfAbsent(name, k -> {
            List<CachedMethod> found = new ArrayList<>();
            // Binder proxies ($Stub$Proxy) are private nested classes; invoking methods declared
            // on them directly fails with IllegalAccessException unless resolved on the public
            // interface they implement.
            for (Class<?> iface : cls.getInterfaces()) {
                if (!java.lang.reflect.Modifier.isPublic(iface.getModifiers())) {
                    continue;
                }
                for (Method method : iface.getMethods()) {
                    if (name.equals(method.getName())) {
                        found.add(new CachedMethod(method));
                    }
                }
            }
            if (found.isEmpty()) {
                for (Method method : cls.getMethods()) {
                    if (name.equals(method.getName())) {
                        if (!java.lang.reflect.Modifier.isPublic(method.getDeclaringClass().getModifiers())) {
                            try {
                                method.setAccessible(true);
                            } catch (Throwable ignored) {
                            }
                        }
                        found.add(new CachedMethod(method));
                    }
                }
            }
            return Collections.unmodifiableList(found);
        });
    }

    /**
     * What came of trying a method with a list of argument shapes.
     *
     * [ran] rather than a null result, because a call that ran and answered nothing is an answer -
     * a device with no other users - and not the same thing as a call that was never made.
     */
    private static final class Invocation {
        boolean ran;
        Object result;
    }

    /**
     * Runs the first of [candidates] that the method accepts.
     *
     * IllegalArgumentException is how reflection reports a list that does not fit the method, and
     * that is the only case worth trying another spelling for. InvocationTargetException means the
     * call reached the platform and the platform refused it, which is an answer rather than a
     * wrong guess, so it is not retried as one.
     */
    private static Invocation invokeFirst(CachedMethod entry, Object target, Object[]... candidates) {
        Invocation outcome = new Invocation();
        int paramCount = entry.paramCount;
        Method method = entry.method;

        for (Object[] args : candidates) {
            if (paramCount != args.length) {
                continue;
            }

            try {
                outcome.result = method.invoke(target, args);
                outcome.ran = true;
                return outcome;
            } catch (IllegalArgumentException ex) {
                // A shape this method does not take: the next candidate is for it.
            } catch (InvocationTargetException ex) {
                Log.w(TAG, method.getName() + " was refused by the platform", ex.getCause());
                return outcome;
            } catch (Throwable tr) {
                Log.w(TAG, method.getName() + " could not be invoked", tr);
                return outcome;
            }
        }

        return outcome;
    }
}
