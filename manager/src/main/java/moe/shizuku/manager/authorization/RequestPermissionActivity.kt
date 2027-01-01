package moe.shizuku.manager.authorization

import android.app.Dialog
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.method.LinkMovementMethod
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.Helps
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.databinding.ConfirmationDialogBinding
import moe.shizuku.manager.ktx.toHtml
import moe.shizuku.manager.utils.Logger.Companion.LOGGER
import moe.shizuku.manager.utils.ShizukuStateMachine
import rikka.core.res.resolveColor
import rikka.html.text.HtmlCompat
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants.REQUEST_PERMISSION_REPLY_ALLOWED
import rikka.shizuku.ShizukuApiConstants.REQUEST_PERMISSION_REPLY_IS_ONETIME

class RequestPermissionActivity : AppActivity() {

    private var dialog: Dialog? = null

    private fun setResult(requestUid: Int, requestPid: Int, requestCode: Int, allowed: Boolean, onetime: Boolean) {
        val data = Bundle()
        data.putBoolean(REQUEST_PERMISSION_REPLY_ALLOWED, allowed)
        data.putBoolean(REQUEST_PERMISSION_REPLY_IS_ONETIME, onetime)
        try {
            Shizuku.dispatchPermissionConfirmationResult(requestUid, requestPid, requestCode, data)
        } catch (e: Throwable) {
            LOGGER.e("dispatchPermissionConfirmationResult")
        }
    }

    private fun checkSelfPermission(): Boolean {
        // A server that is not the adb shell is not limited the way adb is: a root or
        // system one can grant runtime permissions itself, whatever this check answers.
        val notAdbShell = runCatching { Shizuku.getUid() }.getOrDefault(2000) != 2000
        val permission = Shizuku.checkRemotePermission("android.permission.GRANT_RUNTIME_PERMISSIONS") == PackageManager.PERMISSION_GRANTED
        if (permission || notAdbShell) return true

        val icon = getDrawable(R.drawable.ic_system_icon)
        icon?.setTint(theme.resolveColor(android.R.attr.colorAccent))

        val alert = MaterialAlertDialogBuilder(this)
                .setIcon(icon)
                .setTitle("Shizuku: ${getString(R.string.app_management_dialog_adb_is_limited_title)}")
                .setMessage(getString(R.string.app_management_dialog_adb_is_limited_message, Helps.ADB.get()).toHtml(HtmlCompat.FROM_HTML_OPTION_TRIM_WHITESPACE))
                .setPositiveButton(android.R.string.ok, null)
                .setOnDismissListener { finish() }
                .create()
        alert.setOnShowListener {
            (it as AlertDialog).findViewById<TextView>(android.R.id.message)?.movementMethod = LinkMovementMethod.getInstance()
        }
        this.dialog = alert
        try {
            alert.show()
        } catch (ignored: Throwable) {
        }
        return false
    }

    private suspend fun waitForBinder(): Boolean {
        val running = withTimeoutOrNull(5000) {
            ShizukuStateMachine.asFlow().first { it == ShizukuStateMachine.State.RUNNING }
        } != null
        if (!running) {
            LOGGER.e("Binder not received in 5s")
        }
        return running
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val uid = intent.getIntExtra("uid", -1)
        val pid = intent.getIntExtra("pid", -1)
        val requestCode = intent.getIntExtra("requestCode", -1)
        val ai = intent.getParcelableExtra<ApplicationInfo>("applicationInfo")
        if (uid == -1 || pid == -1 || ai == null) {
            finish()
            return
        }

        lifecycleScope.launch {
            if (!waitForBinder()) {
                finish()
                return@launch
            }
            if (isFinishing || isDestroyed) return@launch
            if (!checkSelfPermission()) {
                setResult(uid, pid, requestCode, allowed = false, onetime = true)
                return@launch
            }

            val label = try {
                ai.loadLabel(packageManager)
            } catch (e: Exception) {
                ai.packageName
            }

            var authenticating = false
            val binding = ConfirmationDialogBinding.inflate(layoutInflater).apply {
                fun setButtonsEnabled(enabled: Boolean) {
                    button1.isEnabled = enabled
                    button2.isEnabled = enabled
                    button3.isEnabled = enabled
                }

                fun handleGrant(onetime: Boolean, action: PermissionAction) {
                    if (authenticating) return
                    authenticating = true
                    setButtonsEnabled(false)
                    lifecycleScope.launch {
                        var granted = false
                        try {
                            if (GrantAuthenticator.authenticate(this@RequestPermissionActivity)) {
                                granted = true
                                setResult(uid, pid, requestCode, allowed = true, onetime = onetime)
                                PermissionHistoryLog.record(uid, ai.packageName, action)
                                dialog?.dismiss()
                            }
                        } finally {
                            authenticating = false
                            if (!granted && !isFinishing && !isDestroyed) {
                                setButtonsEnabled(true)
                            }
                        }
                    }
                }

                button1.setOnClickListener {
                    handleGrant(onetime = false, action = PermissionAction.GRANTED)
                }
                button2.setOnClickListener {
                    // This grant lasts only as long as the requesting process, but it still lets
                    // another app borrow the shell, so it asks for the same confirmation as a
                    // permanent grant. A failed prompt leaves the dialog open to try again.
                    handleGrant(onetime = true, action = PermissionAction.GRANTED_ONCE)
                }
                button3.setOnClickListener {
                    if (authenticating) return@setOnClickListener
                    setButtonsEnabled(false)
                    setResult(uid, pid, requestCode, allowed = false, onetime = true)
                    PermissionHistoryLog.record(uid, ai.packageName, PermissionAction.DENIED)
                    dialog?.dismiss()
                }
                title.text = HtmlCompat.fromHtml(getString(R.string.permission_warning_template,
                        label, getString(R.string.permission_group_description)))
            }

            val confirmation = MaterialAlertDialogBuilder(this@RequestPermissionActivity)
                    .setView(binding.root)
                    .setCancelable(false)
                    .setOnDismissListener { finish() }
                    .create()
            confirmation.setCanceledOnTouchOutside(false)
            dialog = confirmation
            confirmation.show()
        }
    }

    override fun onDestroy() {
        dialog?.dismiss()
        dialog = null
        super.onDestroy()
    }
}
