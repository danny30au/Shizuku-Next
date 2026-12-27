package rikka.shizuku.server.util;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.DeadObjectException;
import android.util.Log;

import androidx.annotation.Nullable;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.List;

public final class InstalledPackagesCompat {

    private static final String TAG = "InstalledPackagesCompat";
    private static final int ANDROID_13 = 33;
    private static final String PARCELED_LIST_SLICE = "android.content.pm.ParceledListSlice";

    private static volatile Object sPackageManagerServiceHolder;
    private static volatile Method sPackageManagerGetMethod;
    private static volatile Method sPmGetInstalledPackagesAsUser;
    private static volatile Class<?> sActivityThreadClass;
    private static volatile Method sCurrentActivityThreadMethod;
    private static volatile Method sGetApplicationMethod;
    private static volatile Method sContextGetPackageManagerMethod;
    private static volatile Class<?> sLastListSliceClass;
    private static volatile Method sListSliceGetListMethod;
    private static volatile BinderCompat.ResolvedMethod sGetInstalledPackages13Plus;
    private static volatile BinderCompat.ResolvedMethod sGetInstalledPackagesLegacy;
    private static volatile BinderCompat.ResolvedMethod sQueryIntentActivities13Plus;
    private static volatile BinderCompat.ResolvedMethod sQueryIntentActivitiesLegacy;

    private static final Class<?>[][] SIG_INSTALLED_13_PLUS = {
            {long.class, int.class},
            {long.class, int.class, int.class},
            {int.class, int.class}
    };
    private static final Class<?>[][] SIG_INSTALLED_LEGACY = {
            {int.class, int.class},
            {long.class, int.class}
    };
    private static final Class<?>[][] SIG_QUERY_INTENT_13_PLUS = {
            {Intent.class, String.class, long.class, int.class},
            {Intent.class, String.class, long.class, int.class, int.class},
            {Intent.class, String.class, int.class, int.class}
    };
    private static final Class<?>[][] SIG_QUERY_INTENT_LEGACY = {
            {Intent.class, String.class, int.class, int.class},
            {Intent.class, String.class, long.class, int.class}
    };

    private InstalledPackagesCompat() {
    }

    public static List<PackageInfo> getInstalledPackagesNoThrow(long flags, int userId) {
        try {
            List<PackageInfo> packages = getInstalledPackages(flags, userId);
            return packages == null ? Collections.emptyList() : packages;
        } catch (Throwable e) {
            Log.w(TAG, "getInstalledPackages failed", e);
            return Collections.emptyList();
        }
    }

    /**
     * Installed packages from the package manager service itself, or null when it could not be
     * asked, so a caller can tell a failure from an empty list.
     *
     * For the manager process, where the service binder is wrapped by Shizuku and has to answer
     * as the shell. It skips the caller's package manager because in the app that is the filtered
     * one, and it reads the returned list from whichever slice type the platform gave: Android 17
     * changed the return type of `getInstalledPackages`, which makes the compiled method call in
     * hidden-compat fail with NoSuchMethodError.
     */
    public static List<PackageInfo> getInstalledPackagesFromService(long flags, int userId) {
        try {
            return viaHiddenService(flags, userId);
        } catch (Throwable e) {
            Log.w(TAG, "getInstalledPackages from the package manager service failed", e);
            return null;
        }
    }

    /**
     * Queries matching activities directly from `IPackageManager` (wrapped as shell in the manager
     * process), returning null if the Binder query itself failed so callers can fall back.
     */
    @Nullable
    public static List<ResolveInfo> queryIntentActivitiesFromService(
            Intent intent, @Nullable String resolvedType, long flags, int userId) {
        if (intent == null) {
            return Collections.emptyList();
        }
        try {
            Object packageManager = getPackageManager();
            if (packageManager == null) {
                return null;
            }

            BinderCompat.Invocation outcome;
            if (Build.VERSION.SDK_INT >= ANDROID_13) {
                BinderCompat.ResolvedMethod resolved = sQueryIntentActivities13Plus;
                if (resolved == null || resolved.ownerClass != packageManager.getClass()) {
                    resolved = BinderCompat.resolveFirst(
                            packageManager, "queryIntentActivities", SIG_QUERY_INTENT_13_PLUS);
                    sQueryIntentActivities13Plus = resolved;
                }
                if (resolved != null) {
                    switch (resolved.variant) {
                        case 0:
                            outcome = BinderCompat.invokeResolved(
                                    resolved.method, packageManager, intent, resolvedType, flags, userId);
                            break;
                        case 1:
                            outcome = BinderCompat.invokeResolved(
                                    resolved.method, packageManager, intent, resolvedType, flags, 0, userId);
                            break;
                        default:
                            outcome = BinderCompat.invokeResolved(
                                    resolved.method, packageManager, intent, resolvedType, (int) flags, userId);
                            break;
                    }
                } else {
                    outcome = BinderCompat.invokeFirst(
                            packageManager,
                            "queryIntentActivities",
                            new Object[]{intent, resolvedType, flags, userId},
                            new Object[]{intent, resolvedType, flags, 0, userId},
                            new Object[]{intent, resolvedType, (int) flags, userId}
                    );
                }
            } else {
                BinderCompat.ResolvedMethod resolved = sQueryIntentActivitiesLegacy;
                if (resolved == null || resolved.ownerClass != packageManager.getClass()) {
                    resolved = BinderCompat.resolveFirst(
                            packageManager, "queryIntentActivities", SIG_QUERY_INTENT_LEGACY);
                    sQueryIntentActivitiesLegacy = resolved;
                }
                if (resolved != null) {
                    outcome = resolved.variant == 0
                            ? BinderCompat.invokeResolved(
                                    resolved.method, packageManager, intent, resolvedType, (int) flags, userId)
                            : BinderCompat.invokeResolved(
                                    resolved.method, packageManager, intent, resolvedType, flags, userId);
                } else {
                    outcome = BinderCompat.invokeFirst(
                            packageManager,
                            "queryIntentActivities",
                            new Object[]{intent, resolvedType, (int) flags, userId},
                            new Object[]{intent, resolvedType, flags, userId}
                    );
                }
            }

            if (outcome.thrown instanceof DeadObjectException) {
                clearCachedPackageManager();
                return null;
            }
            if (outcome.thrown != null || !outcome.ran) {
                return null;
            }
            return extractSliceList(outcome.result, "ResolveInfoList");
        } catch (Throwable e) {
            Log.w(TAG, "queryIntentActivities from the package manager service failed", e);
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    public static List<PackageInfo> getInstalledPackages(long flags, int userId) throws ReflectiveOperationException {
        // A process with an Application has a context and so a package manager of its own, and that
        // is the cheap way to the answer. A process without one - this server, a bare app_process -
        // has to build a system context first, which means ActivityThread.systemMain(): a
        // Resources and an overlay configuration, over a second of a loaded phone's time at start-up
        // measured in the server's log (service_manager_slow, idmap2, OverlayConfig) - for a list
        // that the package manager service hands out directly. So there the service is asked first,
        // and the system context is the way out only if it will not answer. The caller is the same
        // uid either way, and the list is the same.
        Object applicationPackageManager = applicationPackageManagerOrNull();
        if (applicationPackageManager != null) {
            try {
                return viaPackageManagerObject(applicationPackageManager, flags, userId);
            } catch (NoSuchMethodException ignored) {
            } catch (Exception e) {
                Log.d(TAG, "getInstalledPackagesAsUser failed, falling back to hidden API", e);
            }
            return viaHiddenService(flags, userId);
        }

        try {
            return viaHiddenService(flags, userId);
        } catch (Exception e) {
            Log.d(TAG, "the package manager service would not list packages, trying a system context", e);
        }
        return viaPackageManagerObject(getSystemContextPackageManager(), flags, userId);
    }

    @SuppressWarnings("unchecked")
    private static List<PackageInfo> viaPackageManagerObject(Object packageManager, long flags, int userId)
            throws ReflectiveOperationException {
        Method method;
        if (android.content.pm.PackageManager.class.isInstance(packageManager)) {
            method = sPmGetInstalledPackagesAsUser;
            if (method == null) {
                try {
                    method = android.content.pm.PackageManager.class.getMethod("getInstalledPackagesAsUser", int.class, int.class);
                } catch (NoSuchMethodException e) {
                    method = packageManager.getClass().getMethod("getInstalledPackagesAsUser", int.class, int.class);
                }
                sPmGetInstalledPackagesAsUser = method;
            }
        } else {
            method = packageManager.getClass().getMethod("getInstalledPackagesAsUser", int.class, int.class);
        }
        Object result = invoke(method, packageManager, (int) flags, userId);
        return result == null ? Collections.emptyList() : (List<PackageInfo>) result;
    }

    @SuppressWarnings("unchecked")
    private static List<PackageInfo> viaHiddenService(long flags, int userId) throws ReflectiveOperationException {
        Object packageManager = getPackageManager();
        if (packageManager == null) {
            throw new IllegalStateException("IPackageManager service is unavailable");
        }

        BinderCompat.Invocation outcome;
        if (Build.VERSION.SDK_INT >= ANDROID_13) {
            BinderCompat.ResolvedMethod resolved = sGetInstalledPackages13Plus;
            if (resolved == null || resolved.ownerClass != packageManager.getClass()) {
                resolved = BinderCompat.resolveFirst(packageManager, "getInstalledPackages", SIG_INSTALLED_13_PLUS);
                sGetInstalledPackages13Plus = resolved;
            }
            if (resolved != null) {
                switch (resolved.variant) {
                    case 0:
                        outcome = BinderCompat.invokeResolved(resolved.method, packageManager, flags, userId);
                        break;
                    case 1:
                        outcome = BinderCompat.invokeResolved(resolved.method, packageManager, flags, 0, userId);
                        break;
                    default:
                        outcome = BinderCompat.invokeResolved(resolved.method, packageManager, (int) flags, userId);
                        break;
                }
            } else {
                outcome = BinderCompat.invokeFirst(
                        packageManager,
                        "getInstalledPackages",
                        new Object[]{flags, userId},
                        new Object[]{flags, 0, userId},
                        new Object[]{(int) flags, userId}
                );
            }
        } else {
            BinderCompat.ResolvedMethod resolved = sGetInstalledPackagesLegacy;
            if (resolved == null || resolved.ownerClass != packageManager.getClass()) {
                resolved = BinderCompat.resolveFirst(packageManager, "getInstalledPackages", SIG_INSTALLED_LEGACY);
                sGetInstalledPackagesLegacy = resolved;
            }
            if (resolved != null) {
                outcome = resolved.variant == 0
                        ? BinderCompat.invokeResolved(resolved.method, packageManager, (int) flags, userId)
                        : BinderCompat.invokeResolved(resolved.method, packageManager, flags, userId);
            } else {
                outcome = BinderCompat.invokeFirst(
                        packageManager,
                        "getInstalledPackages",
                        new Object[]{(int) flags, userId},
                        new Object[]{flags, userId}
                );
            }
        }

        if (outcome.thrown != null) {
            if (outcome.thrown instanceof DeadObjectException) {
                clearCachedPackageManager();
            }
            if (outcome.thrown instanceof ReflectiveOperationException) {
                throw (ReflectiveOperationException) outcome.thrown;
            }
            if (outcome.thrown instanceof RuntimeException) {
                throw (RuntimeException) outcome.thrown;
            }
            if (outcome.thrown instanceof Error) {
                throw (Error) outcome.thrown;
            }
            throw new InvocationTargetException(outcome.thrown);
        }
        if (!outcome.ran) {
            throw new NoSuchMethodException("No matching IPackageManager.getInstalledPackages overload");
        }

        return extractSliceList(outcome.result, "PackageInfoList");
    }

    @SuppressWarnings("unchecked")
    private static <T> List<T> extractSliceList(Object result, String listClassHint)
            throws ReflectiveOperationException {
        if (result == null) {
            return Collections.emptyList();
        }
        if (result instanceof List) {
            return (List<T>) result;
        }

        Class<?> resultClass = result.getClass();
        String resultClassName = resultClass.getName();
        if (resultClassName.startsWith(PARCELED_LIST_SLICE) || resultClassName.contains(listClassHint)) {
            Method getList = (resultClass == sLastListSliceClass) ? sListSliceGetListMethod : null;
            if (getList == null) {
                getList = resultClass.getMethod("getList");
                sListSliceGetListMethod = getList;
                sLastListSliceClass = resultClass;
            }
            Object list = invoke(getList, result);
            return list == null ? Collections.emptyList() : (List<T>) list;
        }

        throw new IllegalStateException("Unsupported slice return type: " + resultClassName);
    }

    private static void clearCachedPackageManager() {
        synchronized (InstalledPackagesCompat.class) {
            sPackageManagerServiceHolder = null;
            sPackageManagerGetMethod = null;
        }
    }

    private static Object getPackageManager() throws ReflectiveOperationException {
        Object service = sPackageManagerServiceHolder;
        Method getMethod = sPackageManagerGetMethod;
        if (service == null || getMethod == null) {
            synchronized (InstalledPackagesCompat.class) {
                service = sPackageManagerServiceHolder;
                getMethod = sPackageManagerGetMethod;
                if (service == null || getMethod == null) {
                    Class<?> servicesClass = Class.forName("rikka.hidden.compat.Services");
                    var field = servicesClass.getDeclaredField("packageManager");
                    field.setAccessible(true);
                    service = field.get(null);
                    if (service == null) {
                        return null;
                    }
                    getMethod = service.getClass().getMethod("get");
                    if (!Modifier.isPublic(getMethod.getDeclaringClass().getModifiers())) {
                        getMethod.setAccessible(true);
                    }
                    sPackageManagerServiceHolder = service;
                    sPackageManagerGetMethod = getMethod;
                }
            }
        }
        return invoke(getMethod, service);
    }

    private static Class<?> activityThreadClass() throws ReflectiveOperationException {
        Class<?> cls = sActivityThreadClass;
        if (cls == null) {
            cls = Class.forName("android.app.ActivityThread");
            sActivityThreadClass = cls;
        }
        return cls;
    }

    /** The package manager of the Application this process has, or null when it has none. */
    private static Object applicationPackageManagerOrNull() throws ReflectiveOperationException {
        Class<?> activityThreadClass = activityThreadClass();
        Method currentMethod = sCurrentActivityThreadMethod;
        if (currentMethod == null) {
            currentMethod = activityThreadClass.getMethod("currentActivityThread");
            sCurrentActivityThreadMethod = currentMethod;
        }
        Object activityThread = currentMethod.invoke(null);
        if (activityThread != null) {
            Method getAppMethod = sGetApplicationMethod;
            if (getAppMethod == null) {
                getAppMethod = activityThreadClass.getMethod("getApplication");
                sGetApplicationMethod = getAppMethod;
            }
            Object application = invoke(getAppMethod, activityThread);
            if (application != null) {
                Method getPmMethod = sContextGetPackageManagerMethod;
                if (getPmMethod == null) {
                    getPmMethod = Context.class.getMethod("getPackageManager");
                    sContextGetPackageManagerMethod = getPmMethod;
                }
                return invoke(getPmMethod, application);
            }
        }
        return null;
    }

    /** The package manager of a system context, which has to be built: the expensive way. */
    private static Object getSystemContextPackageManager() throws ReflectiveOperationException {
        Class<?> activityThreadClass = activityThreadClass();
        Object activityThread = activityThreadClass.getMethod("systemMain").invoke(null);
        Object systemContext = invoke(activityThreadClass.getMethod("getSystemContext"), activityThread);
        Method getPmMethod = sContextGetPackageManagerMethod;
        if (getPmMethod == null) {
            getPmMethod = Context.class.getMethod("getPackageManager");
            sContextGetPackageManagerMethod = getPmMethod;
        }
        return invoke(getPmMethod, systemContext);
    }

    private static Object invoke(Method method, Object receiver, Object... args) throws ReflectiveOperationException {
        if (!Modifier.isPublic(method.getDeclaringClass().getModifiers())) {
            method.setAccessible(true);
        }
        try {
            return method.invoke(receiver, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ReflectiveOperationException) {
                throw (ReflectiveOperationException) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw e;
        }
    }
}
