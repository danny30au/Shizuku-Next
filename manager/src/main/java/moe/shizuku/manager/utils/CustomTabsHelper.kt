package moe.shizuku.manager.utils

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import moe.shizuku.manager.R
import rikka.core.util.ClipboardUtils
import rikka.html.text.HtmlCompat

object CustomTabsHelper {

    @JvmStatic
    fun createBuilder(): CustomTabsIntent.Builder =
        CustomTabsIntent.Builder().setShowTitle(true)

    @JvmStatic
    fun launchHelp(context: Context, uri: Uri): Boolean {
        val builder = createBuilder()
        val uriBuilder = uri.buildUpon()
        if ((context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_YES) != 0) {
            uriBuilder.appendQueryParameter("night", "1")
        }
        return launchUrl(context, builder.build(), uriBuilder.build())
    }

    @JvmStatic
    fun launchUrl(context: Context, uri: Uri): Boolean =
        launchUrl(context, createBuilder().build(), uri)

    private fun launchUrl(
        context: Context,
        customTabsIntent: CustomTabsIntent,
        uri: Uri,
    ): Boolean = try {
        customTabsIntent.launchUrl(context, uri)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }

    private fun findLifecycleOwner(context: Context?): LifecycleOwner? {
        var current = context
        while (current is ContextWrapper) {
            if (current is LifecycleOwner) return current
            current = current.baseContext
        }
        return current as? LifecycleOwner
    }

    @JvmStatic
    fun launchUrlOrCopy(context: Context, url: String?) {
        if (url.isNullOrBlank()) return
        val uri = url.toUri()
        if (launchHelp(context, uri)) return

        val intent = Intent(Intent.ACTION_VIEW, uri)
        try {
            context.startActivity(intent)
        } catch (_: Throwable) {
            runCatching {
                ClipboardUtils.put(context, url)

                val lifecycle = findLifecycleOwner(context)?.lifecycle
                if (lifecycle?.currentState == Lifecycle.State.DESTROYED) return

                val dialog = MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.dialog_cannot_open_browser_title)
                    .setMessage(HtmlCompat.fromHtml(context.getString(R.string.toast_copied_to_clipboard)))
                    .setPositiveButton(android.R.string.ok, null)
                    .create()
                dialog.show()

                if (lifecycle != null) {
                    val observer = object : DefaultLifecycleObserver {
                        override fun onDestroy(owner: LifecycleOwner) {
                            lifecycle.removeObserver(this)
                            if (dialog.isShowing) dialog.dismiss()
                        }
                    }
                    lifecycle.addObserver(observer)
                    dialog.setOnDismissListener { lifecycle.removeObserver(observer) }
                }
            }
        }
    }
}
