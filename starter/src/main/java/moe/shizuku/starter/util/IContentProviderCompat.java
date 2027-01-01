package moe.shizuku.starter.util;

import android.content.AttributionSource;
import android.content.IContentProvider;
import android.os.Build;
import android.os.Bundle;
import android.os.RemoteException;
import android.system.Os;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

public final class IContentProviderCompat {

    private IContentProviderCompat() {
    }

    @Nullable
    public static Bundle call(
            @NonNull IContentProvider provider,
            @Nullable String attributeTag,
            @Nullable String callingPkg,
            @Nullable String authority,
            @Nullable String method,
            @Nullable String arg,
            @Nullable Bundle extras) throws RemoteException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                var attributionSource = new AttributionSource.Builder(Os.getuid())
                        .setAttributionTag(attributeTag)
                        .setPackageName(callingPkg)
                        .build();
                return provider.call(attributionSource, authority, method, arg, extras);
            } catch (LinkageError e) {
                return provider.call(callingPkg, attributeTag, authority, method, arg, extras);
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return provider.call(callingPkg, attributeTag, authority, method, arg, extras);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return provider.call(callingPkg, authority, method, arg, extras);
        } else {
            return provider.call(callingPkg, method, arg, extras);
        }
    }
}
