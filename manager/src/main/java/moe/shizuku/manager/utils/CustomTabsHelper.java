package moe.shizuku.manager.utils;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.res.Configuration;
import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.browser.customtabs.CustomTabsIntent;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;
import androidx.lifecycle.LifecycleOwner;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import moe.shizuku.manager.R;
import rikka.core.util.ClipboardUtils;
import rikka.html.text.HtmlCompat;

/**
 * Created by fytho on 2017/12/15.
 */

public class CustomTabsHelper {

    public static CustomTabsIntent.Builder createBuilder() {
        CustomTabsIntent.Builder builder = new CustomTabsIntent.Builder();
        builder.setShowTitle(true);
        return builder;
    }

    public static boolean launchHelp(Context context, Uri uri) {
        CustomTabsIntent.Builder builder = createBuilder();

        Uri.Builder uriBuilder = uri.buildUpon();
        if ((context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_YES) > 0) {
            uriBuilder.appendQueryParameter("night", "1");
        }

        return launchUrl(context, builder.build(), uriBuilder.build());
    }

    public static boolean launchUrl(Context context, Uri uri) {
        return launchUrl(context, createBuilder().build(), uri);
    }

    private static boolean launchUrl(Context context, CustomTabsIntent customTabsIntent, Uri uri) {
        try {
            customTabsIntent.launchUrl(context, uri);
            return true;
        } catch (ActivityNotFoundException e) {
            return false;
        }
    }

    @Nullable
    private static LifecycleOwner findLifecycleOwner(@Nullable Context context) {
        while (context instanceof ContextWrapper) {
            if (context instanceof LifecycleOwner) {
                return (LifecycleOwner) context;
            }
            context = ((ContextWrapper) context).getBaseContext();
        }
        return context instanceof LifecycleOwner ? (LifecycleOwner) context : null;
    }

    public static void launchUrlOrCopy(Context context, String url) {
        Uri uri = Uri.parse(url);
        if (!launchHelp(context, uri)) {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setData(uri);

            try {
                context.startActivity(intent);
            } catch (Throwable tr) {
                try {
                    ClipboardUtils.put(context, url);

                    LifecycleOwner owner = findLifecycleOwner(context);
                    Lifecycle lifecycle = owner != null ? owner.getLifecycle() : null;
                    if (lifecycle != null && lifecycle.getCurrentState() == Lifecycle.State.DESTROYED) {
                        return;
                    }

                    AlertDialog dialog = new MaterialAlertDialogBuilder(context)
                        .setTitle(R.string.dialog_cannot_open_browser_title)
                        .setMessage(HtmlCompat.fromHtml(context.getString(R.string.toast_copied_to_clipboard)))
                        .setPositiveButton(android.R.string.ok, null)
                        .create();
                    dialog.show();

                    if (lifecycle != null) {
                        LifecycleEventObserver observer = new LifecycleEventObserver() {
                            @Override
                            public void onStateChanged(LifecycleOwner source, Lifecycle.Event event) {
                                if (event == Lifecycle.Event.ON_DESTROY) {
                                    lifecycle.removeObserver(this);
                                    if (dialog.isShowing()) {
                                        dialog.dismiss();
                                    }
                                }
                            }
                        };
                        lifecycle.addObserver(observer);
                        dialog.setOnDismissListener(d -> lifecycle.removeObserver(observer));
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
