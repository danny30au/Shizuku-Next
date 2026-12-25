package rikka.shizuku.server.api;

import android.content.AttributionSource;
import android.content.IContentProvider;
import android.os.Build;
import android.os.Bundle;
import android.os.RemoteException;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import rikka.shizuku.server.ServerLog;
import rikka.shizuku.server.util.BinderCompat;
import rikka.shizuku.server.util.OsUtils;

public class IContentProviderUtils {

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
                        (new AttributionSource.Builder(OsUtils.getUid())).setPackageName(callingPkg).build(),
                        authority,
                        method,
                        arg,
                        extras
                );
            } else if (Build.VERSION.SDK_INT >= 30) {
                return provider.call(callingPkg, (String) null, authority, method, arg, extras);
            } else if (Build.VERSION.SDK_INT >= 29) {
                return provider.call(callingPkg, authority, method, arg, extras);
            } else {
                return provider.call(callingPkg, method, arg, extras);
            }
        } catch (NoSuchMethodError e) {
            return callReflectiveFallback(provider, callingPkg, authority, method, arg, extras);
        }
    }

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
            AttributionSource source = (new AttributionSource.Builder(OsUtils.getUid()))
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
        } else {
            outcome = BinderCompat.invokeFirst(
                    provider,
                    "call",
                    new Object[]{callingPkg, null, authority, method, arg, extras},
                    new Object[]{callingPkg, authority, method, arg, extras},
                    new Object[]{callingPkg, method, arg, extras}
            );
        }

        if (outcome.thrown instanceof RemoteException) {
            throw (RemoteException) outcome.thrown;
        }
        if (outcome.ran) {
            return outcome.result instanceof Bundle ? (Bundle) outcome.result : null;
        }
        ServerLog.mark("could not deliver binder via IContentProvider.call: no matching signature on this platform");
        return null;
    }
}

