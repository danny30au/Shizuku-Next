package rikka.shizuku.server.util;

import android.util.Log;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared reflection helper for invoking hidden system Binder interfaces whose AIDL method
 * signatures drift across Android releases (for example Android 17's `deviceId` additions and
 * future Android 18+ overloads).
 *
 * Methods are resolved on the public AIDL interface implemented by `$Stub$Proxy` before falling
 * back to the runtime class, and candidate argument arrays are checked for type compatibility
 * before invocation so an arity or parameter-type mismatch cleanly advances to the next overload.
 */
public final class BinderCompat {

    private static final String TAG = "ShizukuBinderCompat";
    private static final ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, List<CachedMethod>>> OVERLOAD_CACHE =
            new ConcurrentHashMap<>();

    private static final class CachedMethod {
        final Method method;
        final Class<?>[] paramTypes;

        CachedMethod(Method method) {
            this.method = method;
            this.paramTypes = method.getParameterTypes();
        }
    }

    private BinderCompat() {
    }

    /** Outcome of attempting an overload-matched Binder call. */
    public static final class Invocation {
        public final boolean ran;
        public final Object result;
        public final Throwable thrown;

        private Invocation(boolean ran, Object result, Throwable thrown) {
            this.ran = ran;
            this.result = result;
            this.thrown = thrown;
        }

        static Invocation succeeded(Object result) {
            return new Invocation(true, result, null);
        }

        static Invocation refused(Throwable thrown) {
            return new Invocation(false, null, thrown);
        }

        static Invocation unmatched() {
            return new Invocation(false, null, null);
        }
    }

    /**
     * Resolves and caches every overload of [methodName] on [target], preferring methods declared on
     * public interfaces (such as `IPackageManager` / `IActivityManager`) over private `$Stub$Proxy`
     * nested classes.
     */
    public static List<Method> overloads(Object target, String methodName) {
        List<CachedMethod> cached = cachedOverloads(target, methodName);
        if (cached.isEmpty()) {
            return Collections.emptyList();
        }
        List<Method> result = new ArrayList<>(cached.size());
        for (CachedMethod entry : cached) {
            result.add(entry.method);
        }
        return Collections.unmodifiableList(result);
    }

    private static List<CachedMethod> cachedOverloads(Object target, String methodName) {
        if (target == null || methodName == null) {
            return Collections.emptyList();
        }
        Class<?> cls = target.getClass();
        ConcurrentHashMap<String, List<CachedMethod>> byMethod = OVERLOAD_CACHE.get(cls);
        if (byMethod == null) {
            byMethod = new ConcurrentHashMap<>();
            ConcurrentHashMap<String, List<CachedMethod>> existingMap = OVERLOAD_CACHE.putIfAbsent(cls, byMethod);
            if (existingMap != null) {
                byMethod = existingMap;
            }
        }
        List<CachedMethod> cached = byMethod.get(methodName);
        if (cached != null) {
            return cached;
        }

        List<CachedMethod> found = new ArrayList<>();
        for (Class<?> iface : cls.getInterfaces()) {
            if (!Modifier.isPublic(iface.getModifiers())) {
                continue;
            }
            for (Method method : iface.getMethods()) {
                if (methodName.equals(method.getName())) {
                    found.add(new CachedMethod(method));
                }
            }
        }
        if (found.isEmpty()) {
            for (Method method : cls.getMethods()) {
                if (methodName.equals(method.getName())) {
                    if (!Modifier.isPublic(method.getDeclaringClass().getModifiers())) {
                        try {
                            method.setAccessible(true);
                        } catch (Throwable ignored) {
                        }
                    }
                    found.add(new CachedMethod(method));
                }
            }
        }
        List<CachedMethod> immutable = Collections.unmodifiableList(found);
        List<CachedMethod> existing = byMethod.putIfAbsent(methodName, immutable);
        return existing != null ? existing : immutable;
    }

    /** Cached winning Method + variant index for a fixed target proxy class. */
    public static final class ResolvedMethod {
        public final Class<?> ownerClass;
        public final Method method;
        public final int variant;

        ResolvedMethod(Class<?> ownerClass, Method method, int variant) {
            this.ownerClass = ownerClass;
            this.method = method;
            this.variant = variant;
        }
    }

    /**
     * Resolves the first overload of [methodName] on [target] matching one of [paramSignatures]
     * in priority order, returning null if none match.
     */
    public static ResolvedMethod resolveFirst(Object target, String methodName, Class<?>[]... paramSignatures) {
        if (target == null || methodName == null || paramSignatures == null || paramSignatures.length == 0) {
            return null;
        }
        List<CachedMethod> methods = cachedOverloads(target, methodName);
        if (methods.isEmpty()) {
            return null;
        }
        Class<?> ownerClass = target.getClass();
        for (int variant = 0; variant < paramSignatures.length; variant++) {
            Class<?>[] expected = paramSignatures[variant];
            if (expected == null) {
                continue;
            }
            for (CachedMethod entry : methods) {
                if (exactParameterTypesMatch(entry.paramTypes, expected)) {
                    return new ResolvedMethod(ownerClass, entry.method, variant);
                }
            }
        }
        return null;
    }

    /** Invokes an already-resolved [method] on [target] with [args], unwrapping InvocationTargetException. */
    public static Invocation invokeResolved(Method method, Object target, Object... args) {
        if (method == null || target == null) {
            return Invocation.unmatched();
        }
        try {
            return Invocation.succeeded(method.invoke(target, args));
        } catch (IllegalArgumentException ignored) {
            return Invocation.unmatched();
        } catch (InvocationTargetException ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            Log.w(TAG, method.getName() + " was refused by the platform", cause);
            return Invocation.refused(cause);
        } catch (Throwable tr) {
            Log.w(TAG, method.getName() + " could not be invoked", tr);
            return Invocation.refused(tr);
        }
    }

    private static boolean exactParameterTypesMatch(Class<?>[] declared, Class<?>[] expected) {
        if (declared == null || expected == null || declared.length != expected.length) {
            return false;
        }
        for (int i = 0; i < declared.length; i++) {
            if (declared[i] != expected[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Invokes the first overload of [methodName] on [target] that accepts one of [candidates] in
     * priority order.
     *
     * A signature mismatch advances to the next candidate/overload. An [InvocationTargetException]
     * means the platform accepted the signature and threw an error itself, so it stops immediately
     * and exposes the underlying cause in [Invocation.thrown].
     */
    public static Invocation invokeFirst(Object target, String methodName, Object[]... candidates) {
        if (target == null || methodName == null || candidates == null || candidates.length == 0) {
            return Invocation.unmatched();
        }
        List<CachedMethod> methods = cachedOverloads(target, methodName);
        if (methods.isEmpty()) {
            return Invocation.unmatched();
        }

        for (Object[] args : candidates) {
            if (args == null) {
                continue;
            }
            for (CachedMethod entry : methods) {
                if (!matchesParameters(entry.paramTypes, args)) {
                    continue;
                }
                try {
                    return Invocation.succeeded(entry.method.invoke(target, args));
                } catch (IllegalArgumentException ignored) {
                    // Shape mismatch: continue checking remaining overloads/candidates.
                } catch (InvocationTargetException ex) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    Log.w(TAG, methodName + " was refused by the platform", cause);
                    return Invocation.refused(cause);
                } catch (Throwable tr) {
                    Log.w(TAG, methodName + " could not be invoked", tr);
                    return Invocation.refused(tr);
                }
            }
        }
        return Invocation.unmatched();
    }

    /** Whether [args] can be passed to a method declaring [paramTypes], including primitive boxing. */
    public static boolean matchesParameters(Class<?>[] paramTypes, Object[] args) {
        if (paramTypes == null || args == null || paramTypes.length != args.length) {
            return false;
        }
        for (int i = 0; i < paramTypes.length; i++) {
            if (!isAssignable(paramTypes[i], args[i])) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAssignable(Class<?> paramType, Object arg) {
        if (arg == null) {
            return !paramType.isPrimitive();
        }
        Class<?> argType = arg.getClass();
        if (paramType.isAssignableFrom(argType)) {
            return true;
        }
        if (paramType.isPrimitive()) {
            if (paramType == int.class) return argType == Integer.class;
            if (paramType == long.class) return argType == Long.class;
            if (paramType == boolean.class) return argType == Boolean.class;
            if (paramType == byte.class) return argType == Byte.class;
            if (paramType == short.class) return argType == Short.class;
            if (paramType == char.class) return argType == Character.class;
            if (paramType == float.class) return argType == Float.class;
            if (paramType == double.class) return argType == Double.class;
        }
        return false;
    }
}
