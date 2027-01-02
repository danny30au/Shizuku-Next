package rikka.shizuku.server.api;

import android.content.AttributionSource;
import android.content.IContentProvider;
import android.os.Build;
import android.os.Bundle;
import android.os.RemoteException;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import rikka.shizuku.server.ServerLog;
import rikka.shizuku.server.util.BinderCompat;
import rikka.shizuku.server.util.OsUtils;

public final class IContentProviderUtils {

    private IContentProviderUtils() {
    }

    public static Bundle callCompat(
            @NonNull IContentProvider provider,
            @Nullable String callingPkg,
            @Nullable String authority,
            @Nullable String method,
            @Nullable String arg,
            @Nullable Bundle extras
    ) throws RemoteException {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                return provider.call(
                        new AttributionSource.Builder(OsUtils.getUid()).setPackageName(callingPkg).build(),
                        authority,
                        method,
                        arg,
                        extras
                );
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                return provider.call(callingPkg, (String) null, authority, method, arg, extras);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                return provider.call(callingPkg, authority, method, arg, extras);
            } else {
                return provider.call(callingPkg, method, arg, extras);
            }
        } catch (NoSuchMethodError e) {
            return callReflectiveFallback(provider, callingPkg, authority, method, arg, extras);
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private static final class Api31Signatures {
        static final Class<?>[][] CALL = {
                {AttributionSource.class, String.class, String.class, String.class, Bundle.class},
                {String.class, String.class, String.class, String.class, String.class, Bundle.class},
                {String.class, String.class, String.class, String.class, Bundle.class},
                {String.class, String.class, String.class, Bundle.class}
        };
    }
    private static final Class<?>[][] SIG_CALL_LEGACY = {
            {String.class, String.class, String.class, String.class, String.class, Bundle.class},
            {String.class, String.class, String.class, String.class, Bundle.class},
            {String.class, String.class, String.class, Bundle.class}
    };

    private static volatile BinderCompat.ResolvedMethod sResolvedCall31Plus;
    private static volatile BinderCompat.ResolvedMethod sResolvedCallLegacy;

    private static Bundle callReflectiveFallback(
            @NonNull IContentProvider provider,
            @Nullable String callingPkg,
            @Nullable String authority,
            @Nullable String method,
            @Nullable String arg,
            @Nullable Bundle extras
    ) throws RemoteException {
        BinderCompat.Invocation outcome;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            BinderCompat.ResolvedMethod resolved = sResolvedCall31Plus;
            if (resolved == null || resolved.ownerClass != provider.getClass()) {
                resolved = BinderCompat.resolveFirst(provider, "call", Api31Signatures.CALL);
                sResolvedCall31Plus = resolved;
            }
            if (resolved != null) {
                outcome = switch (resolved.variant) {
                    case 0 -> {
                        var source = new AttributionSource.Builder(OsUtils.getUid())
                                .setPackageName(callingPkg)
                                .build();
                        yield BinderCompat.invokeResolved(resolved.method, provider, source, authority, method, arg, extras);
                    }
                    case 1 -> BinderCompat.invokeResolved(resolved.method, provider, callingPkg, null, authority, method, arg, extras);
                    case 2 -> BinderCompat.invokeResolved(resolved.method, provider, callingPkg, authority, method, arg, extras);
                    default -> BinderCompat.invokeResolved(resolved.method, provider, callingPkg, method, arg, extras);
                };
            } else {
                var source = new AttributionSource.Builder(OsUtils.getUid())
                        .setPackageName(callingPkg)
                        .build();
                outcome = BinderCompat.invokeFirst(
                        provider,
                        "call",
                        new Object[]{source, authority, method, arg, extras},
                        new Object[]{callingPkg, null, authority, method, arg, extras},
                        new Object[]{callingPkg, authority, method, arg, extras},
                        new Object[]{callingPkg, method, arg, extras}
                );
            }
        } else {
            BinderCompat.ResolvedMethod resolved = sResolvedCallLegacy;
            if (resolved == null || resolved.ownerClass != provider.getClass()) {
                resolved = BinderCompat.resolveFirst(provider, "call", SIG_CALL_LEGACY);
                sResolvedCallLegacy = resolved;
            }
            if (resolved != null) {
                outcome = switch (resolved.variant) {
                    case 0 -> BinderCompat.invokeResolved(resolved.method, provider, callingPkg, null, authority, method, arg, extras);
                    case 1 -> BinderCompat.invokeResolved(resolved.method, provider, callingPkg, authority, method, arg, extras);
                    default -> BinderCompat.invokeResolved(resolved.method, provider, callingPkg, method, arg, extras);
                };
            } else {
                outcome = BinderCompat.invokeFirst(
                        provider,
                        "call",
                        new Object[]{callingPkg, null, authority, method, arg, extras},
                        new Object[]{callingPkg, authority, method, arg, extras},
                        new Object[]{callingPkg, method, arg, extras}
                );
            }
        }

        if (outcome.thrown instanceof RemoteException re) {
            throw re;
        }
        if (outcome.ran) {
            return outcome.result instanceof Bundle bundle ? bundle : null;
        }
        ServerLog.mark("could not deliver binder via IContentProvider.call: no matching signature on this platform");
        return null;
    }
}

